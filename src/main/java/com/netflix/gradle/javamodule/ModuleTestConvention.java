/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.netflix.gradle.javaaccess.JavaAccessArguments;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.plugins.jvm.JvmTestSuite;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.language.jvm.tasks.ProcessResources;
import org.gradle.testing.base.TestingExtension;

final class ModuleTestConvention {
    private ModuleTestConvention() {}

    static void configure(Project project, JavaModulePlugin plugin, SourceSet main, Provider<String> moduleName) {
        var objects = project.getObjects();
        var providers = project.getProviders();
        var projectOutputs = objects.fileCollection();
        project.getTasks().withType(JavaCompile.class).configureEach(task -> projectOutputs.from(task.getDestinationDirectory()));
        project.getTasks().withType(ProcessResources.class).configureEach(task ->
                projectOutputs.from(providers.provider(task::getDestinationDir)));
        project.getTasks().withType(Jar.class).configureEach(task -> projectOutputs.from(task.getArchiveFile()));
        var configurations = project.getConfigurations();
        var productionCompile = objects.fileCollection();
        var productionRuntime = objects.fileCollection();
        project.getTasks().named(main.getCompileJavaTaskName(), JavaCompile.class).configure(compile -> {
            productionCompile.from(jars(project, configurations.getByName(main.getCompileClasspathConfigurationName())));
            productionRuntime.from(jars(project, configurations.getByName(main.getRuntimeClasspathConfigurationName())));
        });
        Map<String, TaskProvider<ModuleTestJar>> variants = new LinkedHashMap<>();
        var sourceSets = project.getExtensions().getByType(JavaPluginExtension.class).getSourceSets();
        sourceSets.configureEach(sourceSet -> {
            project.getTasks().named(sourceSet.getCompileJavaTaskName(), JavaCompile.class)
                    .configure(task -> projectOutputs.from(sourceSet.getOutput()));
            if (sourceSet.getName().equals(SourceSet.MAIN_SOURCE_SET_NAME)) {
                return;
            }
            var compile = project.getTasks().named(sourceSet.getCompileJavaTaskName(), JavaCompile.class);
            var explicit = providers.provider(() -> sourceSet.getJava().getSrcDirs().stream()
                    .anyMatch(directory -> new File(directory, "module-info.java").isFile()));
            compile.configure(task -> task.getOptions().getCompilerArgumentProviders().stream()
                    .filter(JavaAccessArguments.class::isInstance).map(JavaAccessArguments.class::cast)
                    .forEach(arguments -> arguments.getClasspathRecipient().set(explicit.zip(moduleName,
                            (present, name) -> present ? "" : name))));
            var localClasses = project.files(providers.provider(sourceSet::getRuntimeClasspath)).filter(projectOutputs::contains);
            var generate = project.getTasks().register(sourceSet.getTaskName("generate", "ModuleInfo"), GenerateModuleInfo.class, task -> {
                plugin.configureGeneration(project, sourceSet, compile, moduleName,
                        objects.newInstance(ModuleDescriptorSpec.class), task);
                task.getExtendDescriptor().set(true);
                task.getBaseClasses().from(localClasses);
                task.getClasspath().from(providers.provider(sourceSet::getCompileClasspath),
                        providers.provider(sourceSet::getRuntimeClasspath));
                task.getModuleClasspath().setFrom(productionCompile);
                task.getRuntimeClasspath().setFrom(productionRuntime);
                task.getAccessArguments().set(Map.of());
                task.getDependencyViolations().set(List.of());
            });
            var descriptor = plugin.registerDescriptorCompilation(project, sourceSet, compile, generate,
                    sourceSet.getOutput().getClassesDirs().plus(localClasses));
            var jar = project.getTasks().register(sourceSet.getTaskName(null, "ModuleJar"), ModuleTestJar.class, task -> {
                task.setDescription("Assembles the source set and its production classes for white-box module tests.");
                task.getArchiveClassifier().set(sourceSet.getName() + "-module");
                task.setDuplicatesStrategy(org.gradle.api.file.DuplicatesStrategy.EXCLUDE);
                task.from(sourceSet.getOutput(), copy -> copy.exclude("module-info.class"));
                // Keep a known producer so dependency discovery does not resolve transforms before their input JARs exist.
                task.getProjectClasses().from(generate.map(GenerateModuleInfo::getBaseClasses));
                task.from(descriptor.flatMap(JavaCompile::getDestinationDirectory));
            });
            variants.put(sourceSet.getName(), jar);
        });
        project.getExtensions().getByType(TestingExtension.class).getSuites().withType(JvmTestSuite.class).configureEach(suite -> {
            var sourceSet = suite.getSources();
            var explicit = providers.provider(() -> sourceSet.getJava().getSrcDirs().stream()
                    .anyMatch(directory -> new File(directory, "module-info.java").isFile()));
            suite.getTargets().configureEach(target -> target.getTestTask().configure(test -> {
                var arguments = objects.newInstance(ModuleTestArguments.class);
                var enabled = explicit.zip(test.getModularity().getInferModulePath(), (present, infer) -> !present && infer);
                arguments.getModuleJar().from(enabled.flatMap(use -> use
                        ? variants.get(sourceSet.getName()).map(task -> List.of(task.getArchiveFile().get()))
                        : providers.provider(List::of)));
                arguments.getRuntimeClasspath().from(productionRuntime);
                arguments.getClasspath().from(providers.provider(test::getClasspath));
                arguments.getJavaVersion().set(test.getJavaLauncher().map(launcher -> launcher.getMetadata().getLanguageVersion().asInt()));
                test.getJvmArgumentProviders().add(arguments);
                test.doFirst(executing -> {
                    var task = (org.gradle.api.tasks.testing.Test) executing;
                    if (!arguments.getModules().isEmpty()) {
                        task.getJvmArgumentProviders().stream().filter(JavaAccessArguments.class::isInstance)
                                .map(JavaAccessArguments.class::cast)
                                .forEach(access -> access.check(task.getPath(), task.getAllJvmArgs(), arguments.getModulePath()));
                    }
                });
            }));
        });
    }

    private static FileCollection jars(Project project, Configuration configuration) {
        return configuration.getIncoming().artifactView(view -> view.getAttributes().attribute(
                LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                project.getObjects().named(LibraryElements.class, LibraryElements.JAR))).getFiles();
    }
}
