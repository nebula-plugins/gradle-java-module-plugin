/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javaaccess;

import java.io.File;
import java.util.Collection;
import java.util.List;
import javax.inject.Inject;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.plugins.ExtensionAware;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.WriteProperties;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;
import org.gradle.jvm.application.tasks.CreateStartScripts;
import org.gradle.language.jvm.tasks.ProcessResources;

public class JavaAccessPlugin implements Plugin<Project> {
    private final ObjectFactory objects;

    @Inject
    public JavaAccessPlugin(ObjectFactory objects) {
        this.objects = objects;
    }

    @Override
    public void apply(Project project) {
        project.getPlugins().withId("java", ignored -> configure(project));
    }

    private void configure(Project project) {
        ConfigurableFileCollection projectOutputs = objects.fileCollection();
        project.getTasks().withType(JavaCompile.class).configureEach(task -> {
            projectOutputs.from(task.getDestinationDirectory());
            var arguments = JavaAccessArguments.getOrCreate(task.getOptions().getCompilerArgumentProviders(), objects);
            arguments.getRuntime().set(false);
            arguments.getProjectOutputs().from(projectOutputs);
            arguments.getClasspath().from(project.provider(task::getClasspath));
        });
        project.getTasks().withType(ProcessResources.class).configureEach(task ->
                projectOutputs.from(project.provider(task::getDestinationDir)));
        project.getTasks().withType(Jar.class).configureEach(task -> projectOutputs.from(task.getArchiveFile()));

        SourceSetContainer sourceSets = project.getExtensions().getByType(SourceSetContainer.class);
        sourceSets.configureEach(sourceSet -> {
            var access = objects.newInstance(JavaAccessSpec.class);
            ((ExtensionAware) sourceSet).getExtensions().add("javaAccess", access);
            var directory = project.getLayout().getBuildDirectory().dir("generated/java-access/" + sourceSet.getName());
            var generate = project.getTasks().register(sourceSet.getTaskName("generate", "JavaAccessMetadata"), WriteProperties.class, task -> {
                task.getDestinationFile().set(directory.map(root -> root.file(JavaAccessMetadata.RESOURCE)));
                task.property(JavaAccessMetadata.EXPORTS, access.getExports().map(values -> operands(values)));
                task.property(JavaAccessMetadata.OPENS, access.getOpens().map(values -> operands(values)));
                task.property(JavaAccessMetadata.NATIVE_ACCESS, access.getNativeAccess().map(values -> sorted(values)));
                task.property(JavaAccessMetadata.FINAL_FIELD_MUTATION, access.getFinalFieldMutation().map(values -> sorted(values)));
            });
            sourceSet.getResources().srcDir(generate.map(task ->
                    task.getDestinationFile().get().getAsFile().getParentFile().getParentFile()));
            project.getTasks().named(sourceSet.getCompileJavaTaskName(), JavaCompile.class).configure(task ->
                    access.applyTo(task));
        });

        project.getTasks().withType(Test.class).configureEach(task -> {
            var arguments = JavaAccessArguments.getOrCreate(task.getJvmArgumentProviders(), objects);
            arguments.getProjectOutputs().from(projectOutputs);
            arguments.getJavaVersion().set(task.getJavaLauncher().map(launcher ->
                    launcher.getMetadata().getLanguageVersion().asInt()));
            arguments.getClasspath().from(project.provider(() -> task.getClasspath().plus(task.getTestClassesDirs())));
            task.doFirst(executing -> {
                var test = (Test) executing;
                boolean modular = test.getModularity().getInferModulePath().get()
                        && test.getTestClassesDirs().getFiles().stream().anyMatch(root -> new File(root, "module-info.class").isFile());
                if (modular) {
                    arguments.check(test.getPath(), test.getAllJvmArgs());
                }
            });
        });
        project.getTasks().withType(JavaExec.class).configureEach(task -> {
            var arguments = JavaAccessArguments.getOrCreate(task.getJvmArgumentProviders(), objects);
            arguments.getProjectOutputs().from(projectOutputs);
            arguments.getJavaVersion().set(task.getJavaLauncher().map(launcher ->
                    launcher.getMetadata().getLanguageVersion().asInt()));
            arguments.getClasspath().from(project.provider(task::getClasspath));
            task.doFirst(executing -> {
                var java = (JavaExec) executing;
                if (java.getMainModule().isPresent() && java.getModularity().getInferModulePath().get()) {
                    arguments.check(java.getPath(), java.getAllJvmArgs());
                }
            });
        });
        var languageVersion = project.getExtensions().getByType(JavaPluginExtension.class).getToolchain().getLanguageVersion();
        project.getTasks().withType(CreateStartScripts.class).configureEach(task -> {
            var arguments = newArguments(projectOutputs);
            arguments.getJavaVersion().set(languageVersion.map(version -> version.asInt()).orElse(Runtime.version().feature()));
            arguments.getClasspath().from(project.provider(task::getClasspath));
            task.doFirst(executing -> {
                var scripts = (CreateStartScripts) executing;
                if (scripts.getMainModule().isPresent() && scripts.getModularity().getInferModulePath().get()) {
                    var options = scripts.getDefaultJvmOpts();
                    arguments.check(scripts.getPath(), options == null ? List.of() : options);
                }
            });
        });
        project.getPlugins().withId("application", ignored -> {
            var application = project.getExtensions().getByType(JavaApplication.class);
            var main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME);
            var access = ((ExtensionAware) main).getExtensions().getByType(JavaAccessSpec.class);
            // The legacy application defaults are a replaceable Iterable, not a collection property.
            project.afterEvaluate(evaluated -> access.applyTo(application));
        });
    }

    private JavaAccessArguments newArguments(ConfigurableFileCollection projectOutputs) {
        var arguments = objects.newInstance(JavaAccessArguments.class);
        arguments.getProjectOutputs().from(projectOutputs);
        return arguments;
    }

    private static String operands(Collection<JavaAccessSpec.PackageAccess> values) {
        return String.join(" ", values.stream().map(JavaAccessSpec.PackageAccess::operand).sorted().toList());
    }

    private static String sorted(Collection<String> values) {
        return String.join(" ", values.stream().sorted().toList());
    }
}
