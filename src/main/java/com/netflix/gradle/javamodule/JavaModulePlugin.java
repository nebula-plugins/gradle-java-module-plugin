/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.netflix.gradle.javaaccess.JavaAccessConvention;
import com.netflix.gradle.javaaccess.JavaAccessSpec;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.type.ArtifactTypeDefinition;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.file.FileTree;
import org.gradle.api.jvm.ModularitySpec;
import org.gradle.api.plugins.ExtensionAware;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.CompileOptions;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.jvm.application.tasks.CreateStartScripts;

public class JavaModulePlugin implements Plugin<Project> {
    private static final Attribute<Boolean> NAMED_MODULE = Attribute.of("com.netflix.module.named", Boolean.class);
    private final ProviderFactory providers;

    @Inject
    public JavaModulePlugin(ProviderFactory providers) {
        this.providers = providers;
    }

    @Override
    public void apply(Project project) {
        var moduleName = project.provider(() -> ModuleNames.fromCoordinates(
                project.getGroup().toString(), project.getName()));
        project.getPlugins().withId("application", ignored -> project.getExtensions().getByType(JavaApplication.class)
                .getMainModule().convention(moduleName));
        project.getPlugins().withId("java", ignored -> {
            JavaAccessConvention.configure(project);
            var dependencies = project.getDependencies();
            dependencies.getArtifactTypes().maybeCreate(ArtifactTypeDefinition.JAR_TYPE)
                    .getAttributes().attribute(NAMED_MODULE, false);
            dependencies.registerTransform(AutomaticModuleNameTransform.class, transform -> {
                transform.getFrom().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE)
                        .attribute(NAMED_MODULE, false);
                transform.getTo().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE)
                        .attribute(NAMED_MODULE, true);
            });
            var javaExtension = project.getExtensions().getByType(JavaPluginExtension.class);
            var modularity = javaExtension.getModularity();
            var javaExtensions = ((ExtensionAware) javaExtension).getExtensions();
            // Kotlin DSL discovers child extensions through the extension schema, not ordinary bean properties.
            if (javaExtensions.findByName("modularity") == null) {
                javaExtensions.add(ModularitySpec.class, "modularity", modularity);
            }
            var descriptor = ((ExtensionAware) modularity).getExtensions()
                    .create("descriptor", ModuleDescriptorSpec.class);
            var sourceSets = javaExtension.getSourceSets();
            sourceSets.configureEach(sourceSet -> {
                project.getConfigurations().named(sourceSet.getCompileClasspathConfigurationName())
                        .configure(configuration -> configuration.getAttributes().attribute(NAMED_MODULE, true));
                project.getConfigurations().named(sourceSet.getRuntimeClasspathConfigurationName())
                        .configure(configuration -> configuration.getAttributes().attribute(NAMED_MODULE, true));
            });
            SourceSet main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME);
            project.getTasks().named(main.getJarTaskName(), Jar.class).configure(jar -> {
                var attributes = jar.getManifest().getAttributes();
                if (attributes.keySet().stream().noneMatch("Automatic-Module-Name"::equalsIgnoreCase)) {
                    attributes.put("Automatic-Module-Name", moduleName);
                }
            });
            TaskProvider<JavaCompile> compile = project.getTasks().named(main.getCompileJavaTaskName(), JavaCompile.class);
            Action<GenerateModuleInfo> conventions = task -> configureGeneration(project, main, compile, moduleName, descriptor, task);
            var generate = project.getTasks().register("generateModuleInfo", GenerateModuleInfo.class, conventions);
            var explicitDescriptors = providers.provider(() -> main.getJava().getSrcDirs().stream()
                    .map(directory -> new File(directory, "module-info.java"))
                    .filter(File::isFile).toList());
            project.getTasks().register("updateModuleInfo", GenerateModuleInfo.class, task -> {
                conventions.execute(task);
                task.setDescription("Updates a source module descriptor when the project is ready.");
                task.getFailOnUnready().set(true);
                task.doNotTrackState("Explicitly updates a user-maintained source file");
                task.getDescriptorSourceFile().set(project.getLayout().file(explicitDescriptors.map(files -> {
                    if (files.size() > 1) {
                        throw new InvalidUserDataException("Multiple source module descriptors; configure updateModuleInfo.descriptorSourceFile explicitly.");
                    }
                    return files.isEmpty()
                            ? new File(main.getJava().getSrcDirs().iterator().next(), "module-info.java")
                            : files.get(0);
                })));
            });
            var generatedSources = explicitDescriptors.map(List::isEmpty).flatMap(absent -> absent
                    ? generate.map(value -> List.of(value.getDescriptorSourceFile().get().getAsFile().getParentFile()))
                    : providers.provider(() -> List.<File>of()));
            main.getAllJava().srcDir(generatedSources);
            main.getAllSource().srcDir(generatedSources);
            compile.configure(task -> task.source(generatedSources));
            project.getPlugins().withId("application", application -> configureApplication(project, compile, moduleName));
            project.getPlugins().withId("maven-publish", publishing ->
                    ModulePublicationSupport.configure(project, main, compile, generate));
        });
    }

    private void configureGeneration(Project project, SourceSet main, TaskProvider<JavaCompile> compile,
            Provider<String> moduleName, ModuleDescriptorSpec descriptor, GenerateModuleInfo task) {
        task.setDescription("Generates a Java module descriptor when the project is ready.");
        task.setGroup("build");
        task.getModuleName().convention(moduleName);
        var sources = main.getJava().matching(patterns -> patterns.exclude("**/module-info.java"));
        // Source directories retain producer dependencies; only the derived package names are task inputs.
        task.getSourcePackages().convention(main.getJava().getSourceDirectories().getElements()
                .map(ignored -> sourcePackages(sources)));
        task.getClasspath().from(main.getCompileClasspath());
        task.getJavaCompiler().set(compile.flatMap(JavaCompile::getJavaCompiler));
        task.getCompilationOptions().set(project.provider(() -> compilationOptions(project, compile.get().getOptions())));
        task.getCompilationSourceCompatibility().set(project.provider(() ->
                compile.get().getSourceCompatibility()));
        task.getCompilationTargetCompatibility().set(project.provider(() ->
                compile.get().getTargetCompatibility()));
        task.getModularity().getInferModulePath().convention(compile.flatMap(java ->
                java.getModularity().getInferModulePath()));
        DependencyInputs.wire(project, main, task.getRequirements(), task.getDependencyViolations());
        task.getOpen().convention(descriptor.getOpen());
        task.getUses().set(descriptor.getUses());
        // Realize descriptor declarations, not tasks, including entries registered through the container API.
        descriptor.getRequires().all(requirement -> task.getSystemRequirements().put(requirement.getName(),
                requirement.getTransitive().zip(requirement.getStaticPhase(), (transitive, staticPhase) -> {
                    var modifiers = new ArrayList<String>();
                    if (transitive) {
                        modifiers.add("transitive");
                    }
                    if (staticPhase) {
                        modifiers.add("static");
                    }
                    return modifiers;
                })));
        descriptor.getExports().all(export -> task.getExports().put(export.getName(), export.getTargets()));
        descriptor.getOpens().all(open -> task.getOpens().put(open.getName(), open.getTargets()));
        descriptor.getProvides().all(service -> task.getProvides().put(service.getName(), service.getProviders()));
        var serviceFiles = main.getResources().matching(patterns -> patterns.include("META-INF/services/*"));
        task.getServiceFiles().from(task.getInferProvides().map(infer -> infer ? serviceFiles : List.of()));
        task.getAccessArguments().set(project.provider(() ->
                accessArguments(project, main, task.getModuleName().get())));
        String output = task.getName().equals("generateModuleInfo") ? "main" : "update";
        task.getCandidateDescriptor().convention(project.getLayout().getBuildDirectory()
                .file("module-info/" + output + "/module-info.java"));
        task.getDescriptorSourceFile().convention(project.getLayout().getBuildDirectory()
                .file("generated/sources/module-info/" + output + "/module-info.java"));
        task.getReadinessReport().convention(project.getLayout().getBuildDirectory()
                .file("reports/java-module/" + output + ".txt"));
    }

    private static CompileOptions compilationOptions(Project project, CompileOptions source) {
        // CompileOptions retains its owning task, so share values and argument providers, not the bean.
        var options = project.getObjects().newInstance(CompileOptions.class);
        options.setEncoding(source.getEncoding());
        options.setDebug(source.isDebug());
        options.getDebugOptions().setDebugLevel(source.getDebugOptions().getDebugLevel());
        options.setDeprecation(source.isDeprecation());
        options.setWarnings(source.isWarnings());
        options.setVerbose(source.isVerbose());
        options.setListFiles(source.isListFiles());
        options.setCompilerArgs(new ArrayList<>(source.getCompilerArgs()));
        options.getCompilerArgumentProviders().addAll(source.getCompilerArgumentProviders());
        options.setBootstrapClasspath(source.getBootstrapClasspath());
        options.setExtensionDirs(source.getExtensionDirs());
        options.getRelease().set(source.getRelease());
        options.getJavaModuleVersion().set(source.getJavaModuleVersion());
        options.getJavaModuleMainClass().set(source.getJavaModuleMainClass());
        options.setFork(source.isFork());
        var fork = options.getForkOptions();
        var sourceFork = source.getForkOptions();
        fork.setMemoryInitialSize(sourceFork.getMemoryInitialSize());
        fork.setMemoryMaximumSize(sourceFork.getMemoryMaximumSize());
        fork.setJvmArgs(sourceFork.getJvmArgs() == null ? null : new ArrayList<>(sourceFork.getJvmArgs()));
        fork.getJvmArgumentProviders().addAll(sourceFork.getJvmArgumentProviders());
        fork.setExecutable(sourceFork.getExecutable());
        fork.setJavaHome(sourceFork.getJavaHome());
        fork.setTempDir(sourceFork.getTempDir());
        return options;
    }

    private static Set<String> sourcePackages(FileTree sources) {
        Set<String> packages = new TreeSet<>();
        sources.visit(details -> {
            if (!details.isDirectory() && details.getName().endsWith(".java")) {
                String name = details.getRelativePath().getParent().getPathString().replace('/', '.');
                if (!name.isEmpty() || !details.getName().equals("package-info.java")) {
                    packages.add(name);
                }
            }
        });
        return packages;
    }

    private void configureApplication(Project project, TaskProvider<JavaCompile> compile, Provider<String> moduleName) {
        var application = project.getExtensions().getByType(JavaApplication.class);
        var inference = project.getExtensions().getByType(JavaPluginExtension.class).getModularity().getInferModulePath();
        // FileContents keeps this deferred across configuration-cache storage, unlike a plain file-existence check.
        var hasDescriptor = providers.fileContents(
                compile.flatMap(java -> java.getDestinationDirectory().file("module-info.class")))
                .getAsBytes().map(bytes -> true).orElse(false);
        project.getTasks().named("run", JavaExec.class).configure(task -> {
            var available = task.getMainModule().orElse("").flatMap(requested -> moduleName.zip(hasDescriptor,
                    (own, present) -> !requested.equals(own) || present));
            // Gradle also uses mainModule to select run's classpath; keep that selection independent of compilation outputs.
            task.getModularity().getInferModulePath().convention(inference.zip(available, (infer, ready) -> infer && ready));
        });
        project.getTasks().named("startScripts", CreateStartScripts.class).configure(task -> {
            var modular = hasDescriptor.zip(task.getModularity().getInferModulePath(), (present, infer) -> present && infer);
            task.getMainModule().set(application.getMainModule().flatMap(requested -> moduleName.zip(modular,
                    (own, enabled) -> !requested.equals(own) || enabled ? requested : null)));
        });
    }

    private static Map<String, List<String>> accessArguments(Project project, SourceSet main, String moduleName) {
        var arguments = new TreeMap<String, List<String>>();
        var access = ((ExtensionAware) main).getExtensions().getByType(JavaAccessSpec.class);
        arguments.put("sourceSets.main.javaAccess", access.getRuntimeArguments().get());

        var application = project.getExtensions().findByType(JavaApplication.class);
        if (application != null && moduleName.equals(application.getMainModule().getOrNull())) {
            var defaults = new ArrayList<String>();
            application.getApplicationDefaultJvmArgs().forEach(defaults::add);
            arguments.put("application.applicationDefaultJvmArgs", defaults);
        }
        return arguments;
    }

}
