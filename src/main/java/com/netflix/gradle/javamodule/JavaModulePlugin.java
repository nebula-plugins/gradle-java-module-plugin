/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.netflix.gradle.javaaccess.JavaAccessArguments;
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
import org.gradle.api.Task;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileTree;
import org.gradle.api.jvm.ModularitySpec;
import org.gradle.api.plugins.ExtensionAware;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.reflect.TypeOf;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.CompileOptions;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;
import org.gradle.jvm.application.tasks.CreateStartScripts;

public class JavaModulePlugin implements Plugin<Project> {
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
            AutomaticModuleNameTransform.configure(project);
            JavaAccessConvention.configure(project);
            var javaExtension = project.getExtensions().getByType(JavaPluginExtension.class);
            var modularity = javaExtension.getModularity();
            var javaExtensions = ((ExtensionAware) javaExtension).getExtensions();
            // Kotlin DSL discovers child extensions through the extension schema, not ordinary bean properties.
            if (javaExtensions.findByName("modularity") == null) {
                javaExtensions.add(ModularitySpec.class, "modularity", modularity);
            }
            var modularityExtensions = ((ExtensionAware) modularity).getExtensions();
            var descriptor = modularityExtensions.create("descriptor", ModuleDescriptorSpec.class);
            modularityExtensions.create("automaticModuleNames", AutomaticModuleNamesSpec.class,
                    project.getDependencies(), project.getConfigurations(), javaExtension);
            var configureArguments = ModuleArguments.configure(project.getObjects(), providers,
                    javaExtension.getToolchain().getLanguageVersion().map(version -> version.asInt())
                            .orElse(Runtime.version().feature()));
            modularityExtensions.add(new TypeOf<Action<Task>>() {}, "configureArguments", configureArguments);
            project.getTasks().withType(JavaCompile.class).configureEach(configureArguments);
            project.getTasks().withType(JavaExec.class).configureEach(configureArguments);
            project.getTasks().withType(Test.class).configureEach(configureArguments);
            project.getTasks().withType(CreateStartScripts.class).configureEach(configureArguments);
            var sourceSets = javaExtension.getSourceSets();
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
            // Sources compile unnamed; descriptor compilation and published access metadata retain the module name.
            compile.configure(task -> task.getOptions().getCompilerArgumentProviders().stream()
                    .filter(JavaAccessArguments.class::isInstance).map(JavaAccessArguments.class::cast)
                    .forEach(arguments -> arguments.getClasspathRecipient().set(explicitDescriptors.flatMap(files ->
                            files.isEmpty() ? moduleName : providers.provider(() -> "")))));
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
            var descriptorCompilation = registerDescriptorCompilation(project, main, compile, generate,
                    main.getOutput().getClassesDirs());
            var generatedClasses = explicitDescriptors.map(List::isEmpty).flatMap(absent -> absent
                    ? descriptorCompilation.map(value -> List.of(value.getDestinationDirectory().get().getAsFile()))
                    : providers.provider(() -> List.<File>of()));
            main.getOutput().dir(generatedClasses);
            var generatedSources = explicitDescriptors.map(List::isEmpty).flatMap(absent -> absent
                    ? generate.map(value -> List.of(value.getDescriptorSourceFile().get().getAsFile().getParentFile()))
                    : providers.provider(() -> List.<File>of()));
            project.getTasks().withType(Jar.class).configureEach(task -> {
                if (task.getName().equals(main.getSourcesJarTaskName())) {
                    task.from(generatedSources);
                }
            });
            ModuleTestConvention.configure(project, this, main, moduleName);
            project.getPlugins().withId("application", application ->
                    configureApplication(project, compile, descriptorCompilation, explicitDescriptors, moduleName));
            project.getPlugins().withId("maven-publish", publishing ->
                    ModulePublicationSupport.configure(project, main, compile, generate));
        });
    }

    void configureGeneration(Project project, SourceSet main, TaskProvider<JavaCompile> compile,
            Provider<String> moduleName, ModuleDescriptorSpec descriptor, GenerateModuleInfo task) {
        task.setDescription("Generates a Java module descriptor when the project is ready.");
        task.setGroup("build");
        task.getModuleName().convention(moduleName);
        var classes = main.getOutput().getClassesDirs();
        task.getCompiledClasses().from(classes);
        var classFiles = classes.getAsFileTree().matching(patterns -> patterns
                .include("**/*.class").exclude("**/module-info.class"));
        task.getPackages().convention(classFiles.getElements().map(ignored -> classPackages(classFiles)));
        task.getJavaCompiler().set(compile.flatMap(JavaCompile::getJavaCompiler));
        task.getCompilationOptions().set(project.provider(() -> compilationOptions(project, compile.get().getOptions())));
        task.getCompilationSourceCompatibility().set(project.provider(() ->
                compile.get().getSourceCompatibility()));
        task.getCompilationTargetCompatibility().set(project.provider(() ->
                compile.get().getTargetCompatibility()));
        task.getModularity().getInferModulePath().convention(compile.flatMap(java ->
                java.getModularity().getInferModulePath()));
        DependencyInputs.wire(project, main, task.getClasspath(), task.getRuntimeClasspath(),
                task.getRequirements(), task.getDependencyViolations());
        task.getOpen().convention(descriptor.getOpen().orElse(task.getOpens().map(Map::isEmpty)));
        task.getUses().set(descriptor.getUses());
        task.getExportsNone().set(descriptor.getExportsNone());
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
        var serviceFiles = main.getResources().matching(patterns -> patterns.include("META-INF/services/*"))
                .plus(classes.getAsFileTree().matching(patterns -> patterns.include("META-INF/services/*")));
        task.getServiceFiles().from(serviceFiles);
        task.getAccessArguments().set(project.provider(() ->
                accessArguments(project, main, task.getModuleName().get())));
        String output = task.getName().equals("updateModuleInfo") ? "update" : main.getName();
        task.getCandidateDescriptor().convention(project.getLayout().getBuildDirectory()
                .file("module-info/" + output + "/module-info.java"));
        task.getDescriptorSourceFile().convention(project.getLayout().getBuildDirectory()
                .file("generated/sources/module-info/" + output + "/module-info.java"));
        task.getReadinessReport().convention(project.getLayout().getBuildDirectory()
                .file("reports/java-module/" + output + ".txt"));
    }

    TaskProvider<JavaCompile> registerDescriptorCompilation(Project project, SourceSet sourceSet,
            TaskProvider<JavaCompile> compile, TaskProvider<GenerateModuleInfo> generate, FileCollection classes) {
        var name = providers.fileContents(generate.flatMap(GenerateModuleInfo::getReadinessReport)).getAsText()
                .map(report -> report.startsWith("ready\n") ? report.lines().skip(1).findFirst().orElseThrow() : "")
                .orElse("");
        return project.getTasks().register(sourceSet.getTaskName("compile", "ModuleInfo"), JavaCompile.class, task -> {
            task.setDescription("Compiles the generated module descriptor.");
            task.setGroup("build");
            task.source(generate.flatMap(GenerateModuleInfo::getDescriptorSourceFile)
                    .map(file -> file.getAsFile().getParentFile()));
            task.setClasspath(project.files(generate.map(GenerateModuleInfo::getModuleClasspath)));
            task.getJavaCompiler().set(compile.flatMap(JavaCompile::getJavaCompiler));
            task.getConventionMapping().map("sourceCompatibility", () -> compile.get().getSourceCompatibility());
            task.getConventionMapping().map("targetCompatibility", () -> compile.get().getTargetCompatibility());
            var options = task.getOptions();
            options.getRelease().set(compile.flatMap(value -> value.getOptions().getRelease()));
            options.getJavaModuleVersion().set(compile.flatMap(value -> value.getOptions().getJavaModuleVersion()));
            options.getJavaModuleMainClass().set(compile.flatMap(value -> value.getOptions().getJavaModuleMainClass()));
            options.setAnnotationProcessorPath(project.files());
            var arguments = project.getObjects().newInstance(ModuleCompilationArguments.class);
            arguments.getModuleName().set(name);
            arguments.getCompiledClasses().from(classes);
            arguments.getCompilationOptions().set(generate.flatMap(GenerateModuleInfo::getCompilationOptions));
            options.getCompilerArgumentProviders().add(arguments);
            String output = sourceSet.getName().equals(SourceSet.MAIN_SOURCE_SET_NAME)
                    ? "module-info" : sourceSet.getName() + "-module-info";
            task.getDestinationDirectory().set(project.getLayout().getBuildDirectory().dir("classes/" + output));
        });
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
        source.getCompilerArgumentProviders().stream().filter(arguments -> !(arguments instanceof ModuleArguments))
                .forEach(arguments -> options.getCompilerArgumentProviders().add(
                        arguments instanceof JavaAccessArguments access ? access.forModuleCompilation() : arguments));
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

    private static Set<String> classPackages(FileTree classes) {
        Set<String> packages = new TreeSet<>();
        classes.visit(details -> {
            if (!details.isDirectory() && details.getName().endsWith(".class")) {
                String name = details.getRelativePath().getParent().getPathString().replace('/', '.');
                if (!name.isEmpty() || !details.getName().equals("package-info.class")) {
                    packages.add(name);
                }
            }
        });
        return packages;
    }

    private void configureApplication(Project project, TaskProvider<JavaCompile> compile,
            TaskProvider<JavaCompile> descriptorCompilation, Provider<List<File>> explicitDescriptors,
            Provider<String> moduleName) {
        var application = project.getExtensions().getByType(JavaApplication.class);
        var inference = project.getExtensions().getByType(JavaPluginExtension.class).getModularity().getInferModulePath();
        // FileContents keeps this deferred across configuration-cache storage, unlike a plain file-existence check.
        var descriptor = explicitDescriptors.flatMap(files -> files.isEmpty()
                ? descriptorCompilation.flatMap(java -> java.getDestinationDirectory().file("module-info.class"))
                : compile.flatMap(java -> java.getDestinationDirectory().file("module-info.class")));
        var hasDescriptor = providers.fileContents(descriptor).getAsBytes().map(bytes -> true).orElse(false);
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
