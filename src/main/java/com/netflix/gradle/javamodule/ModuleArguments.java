/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.netflix.gradle.internal.JavaModuleIdentity;
import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeSet;
import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.JavaVersion;
import org.gradle.api.Task;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;
import org.gradle.internal.jvm.JavaModuleDetector;
import org.gradle.jvm.application.tasks.CreateStartScripts;
import org.gradle.process.CommandLineArgumentProvider;

public abstract class ModuleArguments implements CommandLineArgumentProvider {
    public ModuleArguments() {
        getMainModule().convention("");
        getRuntime().convention(true);
    }

    @Internal
    public abstract ConfigurableFileCollection getClasspath();

    @Internal
    public abstract ConfigurableFileCollection getModuleSources();

    @Internal
    public abstract ConfigurableFileCollection getTestClassesDirs();

    @Internal
    public abstract Property<String> getMainModule();

    @Internal
    public abstract Property<Boolean> getModular();

    @Internal
    public abstract Property<Boolean> getRuntime();

    @Internal
    public abstract Property<Integer> getJavaVersion();

    @Inject
    protected abstract JavaModuleDetector getJavaModuleDetector();

    @Input
    public List<String> getArguments() {
        if (!getModular().get() || getJavaVersion().get() < 9) {
            return List.of();
        }
        if (!getRuntime().get()) {
            if (getModuleSources().isEmpty()) {
                return List.of();
            }
            String name = JavaModuleIdentity.sourceName(getModuleSources().getSingleFile()).orElse("");
            return name.isEmpty() ? List.of() : compilerArguments(getJavaModuleDetector()
                    .inferModulePath(true, getClasspath()).getFiles(), name, getJavaVersion().get(),
                    !getJavaModuleDetector().inferClasspath(true, getClasspath()).isEmpty());
        }
        if (!getTestClassesDirs().isEmpty() && getTestClassesDirs().getFiles().stream()
                .noneMatch(root -> new File(root, "module-info.class").isFile())) {
            return List.of();
        }
        // Use the same split as Gradle, but defer its non-serializable filtered collection until execution.
        return moduleArguments(getJavaModuleDetector().inferModulePath(true, getClasspath()).getFiles(),
                getMainModule().get(), getJavaVersion().get(),
                !getJavaModuleDetector().inferClasspath(true, getClasspath()).isEmpty());
    }

    static List<String> moduleArguments(Collection<File> modulePath, String mainModule, int javaVersion, boolean hasClasspath) {
        var modules = new TreeSet<String>();
        var explicit = new TreeSet<String>();
        for (var entry : modulePath) {
            modules.add(JavaModuleIdentity.read(entry, javaVersion));
            JavaModuleIdentity.explicitName(entry, javaVersion).ifPresent(explicit::add);
        }
        modules.remove(mainModule);
        var arguments = new ArrayList<String>();
        // Automatic modules have no requires edges to their explicit dependencies. Root the selected path, not the descriptor.
        if (!modules.isEmpty()) {
            arguments.add("--add-modules=" + String.join(",", modules));
        }
        if (hasClasspath) {
            arguments.addAll(reads(explicit));
        }
        return arguments;
    }

    static List<String> compilerArguments(Collection<File> modulePath, String moduleName, int javaVersion, boolean hasClasspath) {
        var arguments = new LinkedHashSet<>(moduleArguments(modulePath, moduleName, javaVersion, hasClasspath));
        if (hasClasspath) {
            arguments.addAll(reads(List.of(moduleName)));
        }
        return List.copyOf(arguments);
    }

    private static List<String> reads(Collection<String> modules) {
        return modules.stream().sorted().map(name -> "--add-reads=" + name + "=ALL-UNNAMED").toList();
    }

    @Override
    public Iterable<String> asArguments() {
        return getArguments();
    }

    static Action<Task> configure(ObjectFactory objects, ProviderFactory providers, Provider<Integer> scriptJavaVersion) {
        return task -> {
            if (task instanceof JavaCompile compile) {
                if (compile.getOptions().getCompilerArgumentProviders().stream().anyMatch(ModuleArguments.class::isInstance)) {
                    return;
                }
                var arguments = objects.newInstance(ModuleArguments.class);
                arguments.getRuntime().set(false);
                arguments.getClasspath().from(providers.provider(compile::getClasspath));
                arguments.getModuleSources().from(providers.provider(() ->
                        compile.getSource().filter(file -> file.getName().equals("module-info.java"))));
                arguments.getModular().set(compile.getModularity().getInferModulePath().zip(
                        compile.getOptions().getRelease().orElse(providers.provider(() -> Integer.parseInt(
                                JavaVersion.toVersion(compile.getTargetCompatibility()).getMajorVersion()))),
                        (infer, release) -> infer && release >= 9));
                arguments.getJavaVersion().set(compile.getJavaCompiler().map(compiler ->
                        compiler.getMetadata().getLanguageVersion().asInt()));
                compile.getOptions().getCompilerArgumentProviders().add(arguments);
            } else if (task instanceof JavaExec java) {
                if (java.getJvmArgumentProviders().stream().anyMatch(ModuleArguments.class::isInstance)) {
                    return;
                }
                var arguments = objects.newInstance(ModuleArguments.class);
                arguments.getClasspath().from(providers.provider(java::getClasspath));
                arguments.getMainModule().set(java.getMainModule().orElse(""));
                arguments.getModular().set(java.getMainModule().orElse("")
                        .zip(java.getModularity().getInferModulePath(), (name, infer) -> !name.isEmpty() && infer));
                arguments.getJavaVersion().set(java.getJavaLauncher().map(launcher ->
                        launcher.getMetadata().getLanguageVersion().asInt()));
                java.getJvmArgumentProviders().add(arguments);
            } else if (task instanceof Test test) {
                if (test.getJvmArgumentProviders().stream().anyMatch(ModuleArguments.class::isInstance)) {
                    return;
                }
                var arguments = objects.newInstance(ModuleArguments.class);
                arguments.getClasspath().from(providers.provider(() -> test.getClasspath().plus(test.getTestClassesDirs())));
                arguments.getTestClassesDirs().from(providers.provider(test::getTestClassesDirs));
                arguments.getModular().set(test.getModularity().getInferModulePath());
                arguments.getJavaVersion().set(test.getJavaLauncher().map(launcher ->
                        launcher.getMetadata().getLanguageVersion().asInt()));
                test.getJvmArgumentProviders().add(arguments);
            } else if (task instanceof CreateStartScripts scripts) {
                if (scripts.getExtensions().findByType(ModuleArguments.class) != null) {
                    return;
                }
                var arguments = objects.newInstance(ModuleArguments.class);
                arguments.getClasspath().from(providers.provider(scripts::getClasspath));
                arguments.getMainModule().set(scripts.getMainModule().orElse(""));
                arguments.getModular().set(scripts.getMainModule().orElse("")
                        .zip(scripts.getModularity().getInferModulePath(), (name, infer) -> !name.isEmpty() && infer));
                arguments.getJavaVersion().set(scriptJavaVersion);
                scripts.getExtensions().add("moduleArguments", arguments);
                // Start scripts already track the path and modularity, but have no argument providers or runtime JDK input.
                scripts.getInputs().property("moduleArgumentsJavaVersion", scriptJavaVersion);
                scripts.doFirst(executing -> {
                    var target = (CreateStartScripts) executing;
                    var defaults = new ArrayList<String>();
                    if (target.getDefaultJvmOpts() != null) {
                        target.getDefaultJvmOpts().forEach(defaults::add);
                    }
                    defaults.addAll(arguments.getArguments());
                    target.setDefaultJvmOpts(defaults);
                });
            } else {
                throw new IllegalArgumentException("Unsupported module arguments task: " + task.getPath()
                        + ". Expected JavaCompile, JavaExec, Test or CreateStartScripts.");
            }
        };
    }
}
