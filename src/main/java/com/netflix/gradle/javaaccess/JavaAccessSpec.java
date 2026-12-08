/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javaaccess;

import java.io.Serializable;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import javax.inject.Inject;
import javax.lang.model.SourceVersion;
import org.gradle.api.Task;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.TaskCollection;
import org.gradle.api.tasks.compile.CompileOptions;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.jvm.application.tasks.CreateStartScripts;
import org.gradle.process.JavaForkOptions;

public abstract class JavaAccessSpec {
    public record PackageAccess(String sourceModule, String packageName, String targetModule) implements Serializable {
        public PackageAccess {
            requireModule(sourceModule);
            if (!SourceVersion.isName(packageName)) {
                throw new IllegalArgumentException("Invalid package name: " + packageName);
            }
            requireRecipient(targetModule);
        }

        String operand() {
            return sourceModule + "/" + packageName + "=" + targetModule;
        }
    }

    public JavaAccessSpec() {
        getExports().convention(Set.of());
        getOpens().convention(Set.of());
        getNativeAccess().convention(Set.of());
        getFinalFieldMutation().convention(Set.of());
    }

    public abstract SetProperty<PackageAccess> getExports();
    public abstract SetProperty<PackageAccess> getOpens();
    public abstract SetProperty<String> getNativeAccess();
    public abstract SetProperty<String> getFinalFieldMutation();

    public void exports(String sourceModule, String packageName, String targetModule) {
        getExports().add(new PackageAccess(sourceModule, packageName, targetModule));
    }

    public void opens(String sourceModule, String packageName, String targetModule) {
        getOpens().add(new PackageAccess(sourceModule, packageName, targetModule));
    }

    public void nativeAccess(String moduleName) {
        requireRecipient(moduleName);
        getNativeAccess().add(moduleName);
    }

    public void finalFieldMutation(String moduleName) {
        requireRecipient(moduleName);
        getFinalFieldMutation().add(moduleName);
    }

    @Inject
    protected abstract ObjectFactory getObjects();

    /**
     * Adds runtime grants to a JVM task without replacing its existing arguments.
     */
    public void applyTo(JavaForkOptions options) {
        JavaAccessArguments.getOrCreate(options.getJvmArgumentProviders(), getObjects())
                .getDeclaredArguments().addAll(getRuntimeArguments());
    }

    /**
     * Adds compiler export grants; opens, native access and final-field mutation are runtime-only.
     */
    public void applyTo(CompileOptions options) {
        var arguments = JavaAccessArguments.getOrCreate(options.getCompilerArgumentProviders(), getObjects());
        arguments.getRuntime().set(false);
        arguments.getDeclaredArguments().addAll(getCompilerArguments());
    }

    public void applyTo(JavaCompile task) {
        applyTo(task.getOptions());
    }

    /**
     * Adds runtime grants to the current defaults. A later defaultJvmOpts assignment replaces this configuration.
     */
    public void applyTo(CreateStartScripts task) {
        var arguments = defaults(task.getDefaultJvmOpts());
        task.setDefaultJvmOpts(arguments);
        arguments.granted.getDeclaredArguments().addAll(getRuntimeArguments());
    }

    /**
     * Adds runtime grants to the shared application defaults.
     */
    public void applyTo(JavaApplication application) {
        var arguments = defaults(application.getApplicationDefaultJvmArgs());
        application.setApplicationDefaultJvmArgs(arguments);
        arguments.granted.getDeclaredArguments().addAll(getRuntimeArguments());
    }

    /**
     * Configures supported tasks lazily, including tasks registered after this call.
     */
    public <T extends Task> void applyTo(TaskCollection<T> tasks) {
        tasks.configureEach(task -> {
            if (task instanceof JavaCompile compile) {
                applyTo(compile);
            } else if (task instanceof JavaForkOptions options) {
                applyTo(options);
            } else if (task instanceof CreateStartScripts scripts) {
                applyTo(scripts);
            } else {
                throw new IllegalArgumentException("Unsupported Java access task: " + task.getPath()
                        + ". Expected JavaCompile, JavaForkOptions or CreateStartScripts.");
            }
        });
    }

    public Provider<List<String>> getCompilerArguments() {
        return arguments(false);
    }

    public Provider<List<String>> getRuntimeArguments() {
        return arguments(true);
    }

    private Provider<List<String>> arguments(boolean runtime) {
        var declared = getObjects().listProperty(String.class);
        declared.addAll(getExports().map(values -> values.stream()
                .map(value -> "--add-exports=" + value.operand()).sorted().toList()));
        if (runtime) {
            declared.addAll(getOpens().map(values -> values.stream()
                    .map(value -> "--add-opens=" + value.operand()).sorted().toList()));
            declared.addAll(getNativeAccess().map(values -> moduleArguments("enable-native-access", values)));
            declared.addAll(getFinalFieldMutation().map(values -> moduleArguments("enable-final-field-mutation", values)));
        }
        return declared.map(values -> JavaAccessMetadata.parseArguments(values).arguments(runtime));
    }

    private DefaultArguments defaults(Iterable<String> existing) {
        return existing instanceof DefaultArguments arguments ? arguments
                : new DefaultArguments(existing, getObjects().newInstance(JavaAccessArguments.class));
    }

    private static List<String> moduleArguments(String option, Collection<String> modules) {
        modules.forEach(JavaAccessSpec::requireRecipient);
        return modules.isEmpty() ? List.of() : List.of("--" + option + "=" + String.join(",", modules.stream().sorted().toList()));
    }

    private static final class DefaultArguments extends AbstractList<String> {
        private final Iterable<String> existing;
        private final JavaAccessArguments granted;

        private DefaultArguments(Iterable<String> existing, JavaAccessArguments granted) {
            this.existing = existing == null ? List.of() : existing;
            this.granted = granted;
        }

        private List<String> values() {
            var arguments = new ArrayList<String>();
            existing.forEach(arguments::add);
            arguments.addAll(granted.getArguments());
            return arguments;
        }

        @Override
        public Iterator<String> iterator() {
            return values().iterator();
        }

        @Override
        public String get(int index) {
            return values().get(index);
        }

        @Override
        public int size() {
            return values().size();
        }
    }

    static void requireRecipient(String name) {
        if (!name.equals("ALL-UNNAMED")) {
            requireModule(name);
        }
    }

    private static void requireModule(String name) {
        if (!SourceVersion.isName(name)) {
            throw new IllegalArgumentException("Invalid module name: " + name);
        }
    }
}
