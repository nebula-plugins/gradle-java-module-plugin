/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.netflix.gradle.internal.JavaModuleIdentity;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.JavaVersion;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.ProjectLayout;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.internal.tasks.compile.DefaultJavaCompileSpec;
import org.gradle.api.internal.tasks.compile.JavaCompilerArgumentsBuilder;
import org.gradle.api.jvm.ModularitySpec;
import org.gradle.api.problems.ProblemGroup;
import org.gradle.api.problems.ProblemId;
import org.gradle.api.problems.Problems;
import org.gradle.api.problems.Severity;
import org.gradle.api.problems.internal.ProblemBuilderInternal;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.compile.CompileOptions;
import org.gradle.internal.jvm.JavaModuleDetector;
import org.gradle.jvm.toolchain.JavaCompiler;
import org.gradle.workers.WorkerExecutor;

@CacheableTask
public abstract class GenerateModuleInfo extends DefaultTask {
    private static final ProblemId NOT_READY = ProblemId.create("module-not-ready", "Module is not ready",
            ProblemGroup.create("com.netflix.nebula.java-module", "Java modules"));
    private static final String COMPILER_ARGUMENTS = "compileJava";
    private static final Set<String> ACCESS_OPTIONS = Set.of(
            "--add-exports", "--add-opens", "--enable-native-access", "--enable-final-field-mutation");

    public GenerateModuleInfo() {
        getAccessArguments().convention(Map.of());
        getFailOnUnready().convention(false);
        getOpen().convention(getOpens().map(Map::isEmpty));
        getSystemRequirements().convention(Map.of());
        getExports().convention(Map.of());
        getExportsNone().convention(false);
        getOpens().convention(Map.of());
        getUses().convention(Set.of());
        getProvides().convention(Map.of());
        getPackages().convention(Set.of());
        getExtendDescriptor().convention(false);
        getModuleClasspath().from(getClasspath());
        getRuntimeClasspath().from(getClasspath());
    }

    @Input
    public abstract Property<String> getModuleName();

    @Input
    public abstract SetProperty<String> getPackages();

    @Classpath
    public abstract ConfigurableFileCollection getCompiledClasses();

    @Nested
    public abstract Property<JavaCompiler> getJavaCompiler();

    @Nested
    public abstract ModularitySpec getModularity();

    @Nested
    public abstract Property<CompileOptions> getCompilationOptions();

    @Input
    public abstract Property<String> getCompilationSourceCompatibility();

    @Input
    public abstract Property<String> getCompilationTargetCompatibility();

    @Internal
    public abstract ListProperty<ModuleRequirement> getRequirements();

    // Nested artifact inputs trigger transforms before project JARs are built. The classpath already tracks their files.
    @Input
    public Provider<List<Map<String, Object>>> getRequirementMetadata() {
        return getRequirements().map(requirements -> requirements.stream()
                .map(requirement -> Map.<String, Object>of("identity", requirement.getIdentity().get(),
                        "modifiers", requirement.getModifiers().get()))
                .toList());
    }

    @Input
    public abstract ListProperty<String> getDependencyViolations();

    @Input
    public abstract MapProperty<String, List<String>> getAccessArguments();

    // CompileClasspath normalization omits manifest metadata used to discover automatic modules.
    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    @Classpath
    public abstract ConfigurableFileCollection getModuleClasspath();

    @Classpath
    public abstract ConfigurableFileCollection getRuntimeClasspath();

    @Classpath
    public abstract ConfigurableFileCollection getBaseClasses();

    @Input
    public abstract Property<Boolean> getExtendDescriptor();

    @Input
    public abstract Property<Boolean> getFailOnUnready();

    @Input
    public abstract Property<Boolean> getOpen();

    @Input
    public abstract MapProperty<String, List<String>> getSystemRequirements();

    @Input
    public abstract MapProperty<String, Set<String>> getExports();

    @Input
    public abstract Property<Boolean> getExportsNone();

    @Input
    public abstract MapProperty<String, Set<String>> getOpens();

    @Input
    public abstract SetProperty<String> getUses();

    @Input
    public abstract MapProperty<String, Set<String>> getProvides();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getServiceFiles();

    @OutputFile
    public abstract RegularFileProperty getDescriptorSourceFile();

    @OutputFile
    public abstract RegularFileProperty getCandidateDescriptor();

    @OutputFile
    public abstract RegularFileProperty getReadinessReport();

    @Inject
    protected abstract WorkerExecutor getWorkerExecutor();

    @Inject
    protected abstract JavaModuleDetector getJavaModuleDetector();

    @Inject
    protected abstract ProjectLayout getProjectLayout();

    @Inject
    protected abstract Problems getProblems();

    @TaskAction
    public void generate() {
        try {
            generateDescriptor();
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot generate module metadata and readiness outputs", failure);
        }
    }

    private void generateDescriptor() throws IOException {
        Path generated = getDescriptorSourceFile().get().getAsFile().toPath();
        Path candidate = getCandidateDescriptor().get().getAsFile().toPath();
        Path report = getReadinessReport().get().getAsFile().toPath();
        Files.deleteIfExists(candidate);
        Files.deleteIfExists(report);

        if (!getModularity().getInferModulePath().get()) {
            finish(report, "disabled\nModule-path inference is disabled.\n");
            return;
        }

        if (getExportsNone().get() && !getExports().get().isEmpty()) {
            throw new InvalidUserDataException("exportsNone() cannot be combined with declared exports: "
                    + new TreeSet<>(getExports().get().keySet()));
        }

        String moduleName = getModuleName().get();
        if (getExtendDescriptor().get()) {
            Set<String> names = new TreeSet<>();
            int version = getJavaCompiler().get().getMetadata().getLanguageVersion().asInt();
            for (var entry : getBaseClasses()) {
                if (entry.exists()) {
                    JavaModuleIdentity.explicitName(entry, version).ifPresent(names::add);
                }
            }
            if (names.isEmpty()) {
                finish(report, "disabled\nNo production module descriptor is available.\n");
                return;
            }
            if (names.size() != 1) {
                finish(report, "unready\nCannot combine different production modules: " + names + "\n");
                return;
            }
            moduleName = names.iterator().next();
        }

        Set<String> packages = new TreeSet<>(getPackages().get());
        List<String> violations = new ArrayList<>(getDependencyViolations().get());
        if (packages.remove("")) {
            violations.add("Compiled classes contain a class in the unnamed package.");
        }
        int compilerVersion = getJavaCompiler().get().getMetadata().getLanguageVersion().asInt();
        int sourceVersion = Integer.parseInt(JavaVersion.toVersion(getCompilationSourceCompatibility().get()).getMajorVersion());
        if (compilerVersion < 9 || getCompilationOptions().get().getRelease().getOrElse(sourceVersion) < 9) {
            String violation = "Module descriptors require a compilation toolchain and target of Java 9 or newer.";
            finish(report, "unready\n" + violation + "\n");
            return;
        }

        violations.addAll(accessViolations());

        Path temporary = getTemporaryDir().toPath();
        Path scratchCandidate = temporary.resolve("candidate/module-info.java");
        Path probe = temporary.resolve("probe/module-info.java");
        Path diagnostics = temporary.resolve("violations.txt");
        Files.createDirectories(scratchCandidate.getParent());
        Files.createDirectories(probe.getParent());
        Files.deleteIfExists(scratchCandidate);
        Files.deleteIfExists(probe);
        Files.deleteIfExists(diagnostics);

        String effectiveName = moduleName;
        Map<String, Set<String>> providers = serviceProviders();
        var queue = getWorkerExecutor().processIsolation(spec -> {
            var fork = spec.getForkOptions();
            fork.setExecutable(getJavaCompiler().get().getMetadata().getInstallationPath()
                    .file("bin/java").getAsFile().getAbsolutePath());
            var options = getCompilationOptions().get();
            if (options.isFork()) {
                var compilerFork = options.getForkOptions();
                fork.setMinHeapSize(compilerFork.getMemoryInitialSize());
                fork.setMaxHeapSize(compilerFork.getMemoryMaximumSize());
                fork.jvmArgs(compilerFork.getAllJvmArgs());
            }
        });
        queue.submit(GenerateModuleDescriptor.class, parameters -> {
            parameters.getModuleName().set(effectiveName);
            parameters.getBaseClasses().from(getBaseClasses());
            parameters.getExtendDescriptor().set(getExtendDescriptor());
            parameters.getPackages().set(packages);
            parameters.getCompiledClasses().from(getCompiledClasses());
            parameters.getRelease().set(getCompilationOptions().get().getRelease().getOrElse(
                    Integer.parseInt(JavaVersion.toVersion(getCompilationTargetCompatibility().get()).getMajorVersion())));
            parameters.getClasspath().from(getClasspath());
            parameters.getModulePath().from(getJavaModuleDetector().inferModulePath(true, getModuleClasspath()));
            parameters.getRuntimeModulePath().from(getJavaModuleDetector().inferModulePath(true, getRuntimeClasspath()));
            parameters.getRequirements().set(getRequirements());
            parameters.getSystemRequirements().set(getSystemRequirements());
            parameters.getOpen().set(getOpen());
            parameters.getExports().set(getExports());
            parameters.getExportsNone().set(getExportsNone());
            parameters.getOpens().set(getOpens());
            parameters.getUses().set(getUses());
            parameters.getProvides().set(providers);
            parameters.getViolations().set(violations);
            parameters.getCandidate().set(scratchCandidate.toFile());
            parameters.getProbe().set(probe.toFile());
            parameters.getCompilerArguments().set(compilerArguments(probe, effectiveName));
            parameters.getWorkingDirectory().set(getProjectLayout().getProjectDirectory());
            parameters.getDiagnostics().set(diagnostics.toFile());
        });
        queue.await();

        String readiness;
        String messages = Files.readString(diagnostics);
        if (messages.isEmpty()) {
            copyDescriptor(scratchCandidate, generated);
            readiness = "ready\n" + effectiveName + "\n";
        } else {
            readiness = "unready\n" + messages;
        }
        if (Files.isRegularFile(scratchCandidate)) {
            copyDescriptor(scratchCandidate, candidate);
        }
        finish(report, readiness);
    }

    private Map<String, Set<String>> serviceProviders() throws IOException {
        Map<String, Set<String>> providers = new TreeMap<>();
        for (var file : getServiceFiles()) {
            Set<String> names = providers.computeIfAbsent(file.getName(), ignored -> new TreeSet<>());
            for (String line : Files.readAllLines(file.toPath())) {
                String name = line.split("#", 2)[0].trim();
                if (!name.isEmpty()) {
                    names.add(name);
                }
            }
        }
        providers.values().removeIf(Set::isEmpty);
        getProvides().get().forEach((service, names) ->
                providers.computeIfAbsent(service, ignored -> new TreeSet<>()).addAll(names));
        return providers;
    }

    private void finish(Path report, String readiness) throws IOException {
        writeReport(report, readiness);
        if (readiness.startsWith("ready\n")) {
            return;
        }
        boolean required = getFailOnUnready().get();
        if (readiness.startsWith("disabled\n") && !required) {
            Files.deleteIfExists(getDescriptorSourceFile().get().getAsFile().toPath());
            return;
        }
        var reporter = getProblems().getReporter();
        var problem = reporter.create(NOT_READY, spec -> {
            // Public severity(...) is a no-op in Gradle 9.6; report(...) otherwise defaults to WARNING.
            // https://github.com/gradle/gradle/blob/v9.6.1/platforms/ide/problems-api/src/main/java/org/gradle/api/problems/ProblemSpec.java
            ((ProblemBuilderInternal) spec).internalSeverity(required ? Severity.ERROR : Severity.ADVICE);
            spec.contextualLabel("Module '" + getModuleName().get() + "' is not ready")
                    .details(readiness.substring(readiness.indexOf('\n') + 1).strip())
                    .fileLocation(report.toAbsolutePath().toString())
                    .solution("Resolve the readiness violations recorded in " + report + " before adopting this module.");
        });
        if (required) {
            throw reporter.throwing(new GradleException(
                    "Module descriptor is required but the project is not ready:\n" + readiness), problem);
        }
        Files.deleteIfExists(getDescriptorSourceFile().get().getAsFile().toPath());
        reporter.report(problem);
    }

    private List<String> accessViolations() {
        var configured = new TreeMap<>(getAccessArguments().get());
        configured.put(COMPILER_ARGUMENTS, getCompilationOptions().get().getAllCompilerArgs());
        var violations = new TreeSet<String>();
        for (var entry : configured.entrySet()) {
            var arguments = entry.getValue().iterator();
            while (arguments.hasNext()) {
                String argument = arguments.next();
                int equals = argument.indexOf('=');
                String option = equals < 0 ? argument : argument.substring(0, equals);
                if (!ACCESS_OPTIONS.contains(option)) {
                    continue;
                }
                String operand;
                if (equals >= 0) {
                    operand = argument.substring(equals + 1);
                } else if (arguments.hasNext()) {
                    operand = arguments.next();
                } else {
                    continue;
                }
                String recipients = option.equals("--add-exports") || option.equals("--add-opens")
                        ? operand.substring(operand.lastIndexOf('=') + 1) : operand;
                if (Arrays.asList(recipients.split(",", -1)).contains("ALL-UNNAMED")) {
                    violations.add("Access grant in " + entry.getKey() + " targets ALL-UNNAMED: " + option + "=" + operand
                            + ". Declare an explicit recipient before adopting module '" + getModuleName().get() + "'.");
                }
            }
        }
        return List.copyOf(violations);
    }

    private List<String> compilerArguments(Path source, String moduleName) {
        var options = getCompilationOptions().get();
        var spec = new DefaultJavaCompileSpec();
        spec.setCompileOptions(options);
        spec.setCompileClasspath(List.copyOf(getJavaModuleDetector().inferClasspath(true, getModuleClasspath()).getFiles()));
        spec.setModulePath(List.copyOf(getJavaModuleDetector().inferModulePath(true, getModuleClasspath()).getFiles()));
        spec.setRelease(options.getRelease().getOrNull());
        spec.setSourceCompatibility(getCompilationSourceCompatibility().get());
        spec.setTargetCompatibility(getCompilationTargetCompatibility().get());
        spec.setAnnotationProcessorPath(List.of());
        var probeOptions = spec.getCompileOptions();
        probeOptions.setSourcepath(List.of(source.getParent().toFile()));
        probeOptions.setAnnotationProcessorGeneratedSourcesDirectory(null);
        probeOptions.setHeaderOutputDirectory(null);
        if (!probeOptions.getCompilerArgs().contains("-proc:none")) {
            probeOptions.getCompilerArgs().add("-proc:none");
        }
        var arguments = new ArrayList<>(new JavaCompilerArgumentsBuilder(spec).build());
        arguments.addAll(ModuleArguments.compilerArguments(spec.getModulePath(), moduleName,
                getJavaCompiler().get().getMetadata().getLanguageVersion().asInt(), !spec.getCompileClasspath().isEmpty()));
        return arguments;
    }

    private static void copyDescriptor(Path source, Path destination) throws IOException {
        Files.createDirectories(destination.getParent());
        Path staged = Files.createTempFile(destination.getParent(), ".module-info-", ".java");
        try {
            Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING);
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void writeReport(Path report, String contents) throws IOException {
        Files.createDirectories(report.getParent());
        Files.writeString(report, contents);
    }
}
