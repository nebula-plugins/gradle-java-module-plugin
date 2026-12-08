/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.sun.source.util.JavacTask;
import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.module.ModuleDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.workers.WorkAction;
import org.gradle.workers.WorkParameters;

public abstract class GenerateModuleDescriptor implements WorkAction<GenerateModuleDescriptor.Parameters> {
    public interface Parameters extends WorkParameters {
        Property<String> getModuleName();
        SetProperty<String> getSourcePackages();
        ConfigurableFileCollection getClasspath();
        ListProperty<ModuleRequirement> getRequirements();
        MapProperty<String, List<String>> getSystemRequirements();
        Property<Boolean> getOpen();
        Property<Boolean> getInferExports();
        MapProperty<String, Set<String>> getExports();
        MapProperty<String, Set<String>> getOpens();
        SetProperty<String> getUses();
        MapProperty<String, Set<String>> getProvides();
        ListProperty<String> getViolations();
        RegularFileProperty getCandidate();
        RegularFileProperty getProbe();
        ListProperty<String> getCompilerArguments();
        DirectoryProperty getWorkingDirectory();
        RegularFileProperty getDiagnostics();
    }

    @Override
    public void execute() {
        try {
            generate();
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot generate module descriptor", failure);
        }
    }

    private void generate() throws IOException {
        Parameters parameters = getParameters();
        String name = parameters.getModuleName().get();
        ModuleDescriptor.Builder builder;
        try {
            builder = parameters.getOpen().get() ? ModuleDescriptor.newOpenModule(name) : ModuleDescriptor.newModule(name);
        } catch (IllegalArgumentException invalidName) {
            report(List.of("Invalid module name '" + name + "': " + invalidName.getMessage()));
            return;
        }

        List<Path> classpath = parameters.getClasspath().getFiles().stream()
                .map(file -> file.toPath().toAbsolutePath().normalize()).sorted().collect(Collectors.toList());
        Map<Path, String> identities = new LinkedHashMap<>();
        List<ModuleRequirement> requirements = parameters.getRequirements().get();
        for (ModuleRequirement requirement : requirements) {
            requirement.getArtifacts().forEach(artifact -> identities.put(artifact.toPath().toAbsolutePath().normalize(),
                    requirement.getIdentity().get()));
        }
        ModulePathInventory.Inventory modules = ModulePathInventory.inspect(
                classpath, identities, name, parameters.getSourcePackages().get());
        List<String> violations = new ArrayList<>(parameters.getViolations().get());
        violations.addAll(modules.violations());
        requirements(requirements, name, builder, modules.descriptors());
        Set<String> externalNames = modules.descriptors().values().stream()
                .map(ModuleDescriptor::name).collect(java.util.stream.Collectors.toSet());
        parameters.getSystemRequirements().get().forEach((required, flags) -> {
            if (externalNames.contains(required)) {
                violations.add("Explicit requirement '" + required + "' is an external module. Declare external requirements through Gradle dependencies.");
            } else {
                builder.requires(modifiers(flags), required);
            }
        });
        Map<String, Set<String>> exports = new TreeMap<>();
        if (parameters.getInferExports().get()) {
            parameters.getSourcePackages().get().forEach(pkg -> exports.put(pkg, Set.of()));
        }
        exports.putAll(parameters.getExports().get());
        exports.forEach((pkg, targets) -> {
            if (targets.isEmpty()) {
                builder.exports(pkg);
            } else {
                builder.exports(pkg, targets);
            }
        });
        parameters.getOpens().get().forEach((pkg, targets) -> {
            if (targets.isEmpty()) {
                builder.opens(pkg);
            } else {
                builder.opens(pkg, targets);
            }
        });
        parameters.getUses().get().forEach(builder::uses);
        parameters.getProvides().get().forEach((service, providers) -> builder.provides(service, providers.stream().sorted().collect(Collectors.toList())));
        ModuleDescriptor descriptor = builder.build();
        Files.write(parameters.getCandidate().get().getAsFile().toPath(), render(descriptor, true).getBytes(StandardCharsets.UTF_8));
        if (violations.isEmpty()) {
            Files.write(parameters.getProbe().get().getAsFile().toPath(), render(descriptor, false).getBytes(StandardCharsets.UTF_8));
            violations.addAll(analyze());
        }
        report(violations);
    }

    private List<String> analyze() throws IOException {
        Parameters parameters = getParameters();
        JavaCompiler compiler = Objects.requireNonNull(ToolProvider.getSystemJavaCompiler(),
                "The compilation toolchain does not provide a Java compiler");
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StringWriter output = new StringWriter();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Path workingDirectory = parameters.getWorkingDirectory().get().getAsFile().toPath();
            // Gradle workers have a fixed working directory; compiler paths belong to the consuming project.
            files.setPathFactory((first, more) -> workingDirectory.resolve(Paths.get(first, more)));
            JavacTask task = (JavacTask) compiler.getTask(output, files, diagnostics, parameters.getCompilerArguments().get(), null,
                    files.getJavaFileObjectsFromPaths(List.of(parameters.getProbe().get().getAsFile().toPath())));
            task.analyze();
        }
        if (diagnostics.getDiagnostics().stream().noneMatch(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)) {
            return List.of();
        }
        List<String> violations = new ArrayList<>();
        violations.add("Module graph analysis failed.");
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            String location = diagnostic.getSource() == null ? ""
                    : diagnostic.getSource().getName() + ":" + diagnostic.getLineNumber() + ": ";
            violations.add(location + diagnostic.getMessage(Locale.ROOT));
        }
        if (!output.toString().trim().isEmpty()) {
            violations.add(output.toString().trim());
        }
        return violations;
    }

    private static void requirements(List<ModuleRequirement> inputs, String moduleName, ModuleDescriptor.Builder builder,
            Map<Path, ModuleDescriptor> descriptors) {
        Map<String, Set<ModuleDescriptor.Requires.Modifier>> requirements = new TreeMap<>();
        for (ModuleRequirement input : inputs) {
            Set<ModuleDescriptor.Requires.Modifier> modifiers = modifiers(input.getModifiers().get());
            for (File artifact : input.getArtifacts()) {
                ModuleDescriptor descriptor = descriptors.get(artifact.toPath().toAbsolutePath().normalize());
                if (descriptor == null || descriptor.name().equals(moduleName)) {
                    continue;
                }
                requirements.merge(descriptor.name(), EnumSet.copyOf(modifiers), (left, right) -> {
                    if (!right.contains(ModuleDescriptor.Requires.Modifier.STATIC)) {
                        left.remove(ModuleDescriptor.Requires.Modifier.STATIC);
                    }
                    if (right.contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE)) {
                        left.add(ModuleDescriptor.Requires.Modifier.TRANSITIVE);
                    }
                    return left;
                });
            }
        }
        requirements.forEach((name, modifiers) -> builder.requires(modifiers, name));
    }

    private static Set<ModuleDescriptor.Requires.Modifier> modifiers(Iterable<String> names) {
        Set<ModuleDescriptor.Requires.Modifier> modifiers = EnumSet.noneOf(ModuleDescriptor.Requires.Modifier.class);
        names.forEach(name -> modifiers.add(ModuleDescriptor.Requires.Modifier.valueOf(name.toUpperCase(java.util.Locale.ROOT))));
        return modifiers;
    }

    private static String render(ModuleDescriptor descriptor, boolean includeDeclarations) {
        StringBuilder source = new StringBuilder(descriptor.isOpen() ? "open module " : "module ")
                .append(descriptor.name()).append(" {\n");
        descriptor.requires().stream()
                .filter(requirement -> !requirement.modifiers().contains(ModuleDescriptor.Requires.Modifier.MANDATED))
                .sorted(java.util.Comparator.comparing(ModuleDescriptor.Requires::name))
                .forEach(requirement -> {
                    source.append("    requires ");
                    if (requirement.modifiers().contains(ModuleDescriptor.Requires.Modifier.STATIC)) {
                        source.append("static ");
                    }
                    if (requirement.modifiers().contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE)) {
                        source.append("transitive ");
                    }
                    source.append(requirement.name()).append(";\n");
                });
        if (includeDeclarations) {
            descriptor.exports().stream().sorted(Comparator.comparing(ModuleDescriptor.Exports::source))
                    .forEach(export -> packageDirective(source, "exports", export.source(), export.targets()));
            descriptor.opens().stream().sorted(Comparator.comparing(ModuleDescriptor.Opens::source))
                    .forEach(open -> packageDirective(source, "opens", open.source(), open.targets()));
            descriptor.uses().stream().sorted()
                    .forEach(service -> source.append("    uses ").append(service).append(";\n"));
            descriptor.provides().stream().sorted(Comparator.comparing(ModuleDescriptor.Provides::service))
                    .forEach(provides -> source.append("    provides ").append(provides.service()).append(" with ")
                            .append(String.join(", ", provides.providers())).append(";\n"));
        }
        return source.append("}\n").toString();
    }

    private static void packageDirective(StringBuilder source, String directive, String pkg, Set<String> targets) {
        source.append("    ").append(directive).append(' ').append(pkg);
        if (!targets.isEmpty()) {
            source.append(" to ").append(String.join(", ", targets.stream().sorted().collect(Collectors.toList())));
        }
        source.append(";\n");
    }

    private void report(List<String> violations) throws IOException {
        Files.write(getParameters().getDiagnostics().get().getAsFile().toPath(), violations);
    }
}
