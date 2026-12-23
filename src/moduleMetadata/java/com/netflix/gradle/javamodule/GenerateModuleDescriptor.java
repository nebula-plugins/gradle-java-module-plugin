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
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.module.Configuration;
import java.lang.module.FindException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.lang.module.ResolutionException;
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
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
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
        ConfigurableFileCollection getBaseClasses();
        Property<Boolean> getExtendDescriptor();
        SetProperty<String> getPackages();
        ConfigurableFileCollection getCompiledClasses();
        Property<Integer> getRelease();
        ConfigurableFileCollection getClasspath();
        ConfigurableFileCollection getModulePath();
        ConfigurableFileCollection getRuntimeModulePath();
        ListProperty<ModuleRequirement> getRequirements();
        MapProperty<String, List<String>> getSystemRequirements();
        Property<Boolean> getOpen();
        MapProperty<String, Set<String>> getExports();
        Property<Boolean> getExportsNone();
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
        if (parameters.getExtendDescriptor().get()) {
            extend();
            return;
        }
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
                parameters.getModulePath().getFiles().stream().map(file -> file.toPath().toAbsolutePath().normalize())
                        .sorted().collect(Collectors.toList()), identities, name, parameters.getPackages().get());
        List<String> violations = new ArrayList<>(parameters.getViolations().get());
        violations.addAll(modules.violations());
        requirements(requirements, name, builder, modules.descriptors());
        Set<String> externalNames = modules.descriptors().values().stream()
                .map(ModuleDescriptor::name).collect(java.util.stream.Collectors.toSet());
        Map<String, List<String>> systemRequirements = new TreeMap<>();
        if (violations.isEmpty()) {
            for (String required : platformRequirements(classpath, violations)) {
                systemRequirements.put(required, List.of());
            }
        }
        systemRequirements.putAll(parameters.getSystemRequirements().get());
        systemRequirements.forEach((required, flags) -> {
            if (externalNames.contains(required)) {
                violations.add("Explicit requirement '" + required + "' is an external module. Declare external requirements through Gradle dependencies.");
            } else {
                builder.requires(modifiers(flags), required);
            }
        });
        Map<String, Set<String>> exports = new TreeMap<>(parameters.getExports().get());
        if (exports.isEmpty() && !parameters.getExportsNone().get()) {
            parameters.getPackages().get().forEach(pkg -> exports.put(pkg, Set.of()));
        }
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
        if (violations.isEmpty()) {
            violations.addAll(analyzeRuntime(descriptor));
        }
        report(violations);
    }

    private void extend() throws IOException {
        Parameters parameters = getParameters();
        String name = parameters.getModuleName().get();
        ModuleDescriptor.Builder builder = ModuleDescriptor.newOpenModule(name);
        Map<String, Set<ModuleDescriptor.Requires.Modifier>> requirements = new TreeMap<>();
        Map<String, Set<String>> exports = new TreeMap<>();
        Set<String> uses = new TreeSet<>(parameters.getUses().get());
        Map<String, Set<String>> provides = new TreeMap<>();
        for (File entry : parameters.getBaseClasses()) {
            if (!entry.exists()) {
                continue;
            }
            ModuleDescriptor base;
            if (entry.isDirectory()) {
                Path descriptor = entry.toPath().resolve("module-info.class");
                if (!Files.isRegularFile(descriptor)) {
                    continue;
                }
                try (InputStream input = Files.newInputStream(descriptor)) {
                    base = ModuleDescriptor.read(input);
                }
            } else {
                try (JarFile jar = new JarFile(entry, false, JarFile.OPEN_READ, Runtime.version())) {
                    JarEntry descriptor = jar.getJarEntry("module-info.class");
                    if (descriptor == null) {
                        continue;
                    }
                    try (InputStream input = jar.getInputStream(descriptor)) {
                        base = ModuleDescriptor.read(input);
                    }
                }
            }
            for (ModuleDescriptor.Requires requirement : base.requires()) {
                if (!requirement.name().equals("java.base")) {
                    requirements.merge(requirement.name(), new TreeSet<>(requirement.modifiers()), (left, right) -> {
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
            base.exports().forEach(export -> exports.merge(export.source(), export.targets(), (left, right) -> {
                if (left.isEmpty() || right.isEmpty()) {
                    return Set.of();
                }
                Set<String> targets = new TreeSet<>(left);
                targets.addAll(right);
                return targets;
            }));
            uses.addAll(base.uses());
            base.provides().forEach(service -> provides.computeIfAbsent(service.service(), ignored -> new TreeSet<>())
                    .addAll(service.providers()));
        }
        List<String> violations = new ArrayList<>();
        List<Path> classpath = parameters.getClasspath().getFiles().stream().map(File::toPath).collect(Collectors.toList());
        for (String module : platformRequirements(classpath, violations)) {
            requirements.computeIfAbsent(module, ignored -> Set.of());
        }
        requirements.forEach((required, modifiers) -> builder.requires(modifiers, required));
        exports.forEach((pkg, targets) -> {
            if (targets.isEmpty()) {
                builder.exports(pkg);
            } else {
                builder.exports(pkg, targets);
            }
        });
        uses.forEach(builder::uses);
        parameters.getProvides().get().forEach((service, implementations) ->
                provides.computeIfAbsent(service, ignored -> new TreeSet<>()).addAll(implementations));
        provides.forEach((service, implementations) -> builder.provides(service, new ArrayList<>(implementations)));
        ModuleDescriptor descriptor = builder.build();
        Files.write(parameters.getCandidate().get().getAsFile().toPath(), render(descriptor, true).getBytes(StandardCharsets.UTF_8));
        if (violations.isEmpty()) {
            Files.write(parameters.getProbe().get().getAsFile().toPath(), render(descriptor, false).getBytes(StandardCharsets.UTF_8));
            violations.addAll(analyze());
        }
        if (violations.isEmpty()) {
            violations.addAll(analyzeRuntime(descriptor));
        }
        report(violations);
    }

    private List<String> analyzeRuntime(ModuleDescriptor descriptor) throws IOException {
        List<Path> paths = getParameters().getRuntimeModulePath().getFiles().stream()
                .map(file -> file.toPath().toAbsolutePath().normalize()).sorted().collect(Collectors.toList());
        Set<String> packages = new TreeSet<>(getParameters().getPackages().get());
        packages.addAll(descriptor.packages());
        ModulePathInventory.Inventory inventory = ModulePathInventory.inspect(paths, Map.of(), descriptor.name(), packages);
        if (!inventory.violations().isEmpty()) {
            return inventory.violations().stream().map(message -> "Runtime module path: " + message).collect(Collectors.toList());
        }
        // The project's descriptor is not compiled yet. Resolution needs its metadata, not module contents.
        ModuleReference project = new ModuleReference(descriptor, null) {
            @Override
            public ModuleReader open() {
                throw new UnsupportedOperationException("Module contents are not available during descriptor generation");
            }
        };
        ModuleFinder own = new ModuleFinder() {
            @Override
            public Optional<ModuleReference> find(String name) {
                return descriptor.name().equals(name) ? Optional.of(project) : Optional.empty();
            }

            @Override
            public Set<ModuleReference> findAll() {
                return Set.of(project);
            }
        };
        ModuleFinder dependencies = ModuleFinder.of(paths.toArray(new Path[0]));
        Set<String> roots = new TreeSet<>();
        roots.add(descriptor.name());
        roots.addAll(inventory.descriptors().values().stream().map(ModuleDescriptor::name).collect(Collectors.toSet()));
        try {
            // Runtime conventions root every named dependency, including those absent from the compile path.
            Configuration.empty().resolveAndBind(ModuleFinder.compose(own, dependencies), ModuleFinder.ofSystem(), roots);
            return List.of();
        } catch (FindException | ResolutionException invalidGraph) {
            return List.of("Runtime module graph analysis failed.", invalidGraph.getMessage());
        }
    }

    private Set<String> platformRequirements(List<Path> classpath, List<String> violations) {
        Parameters parameters = getParameters();
        List<Path> classes = parameters.getCompiledClasses().getFiles().stream()
                .map(File::toPath).filter(Files::isDirectory).sorted().collect(Collectors.toList());
        if (classes.isEmpty()) {
            return Set.of();
        }
        java.util.spi.ToolProvider jdeps = java.util.spi.ToolProvider.findFirst("jdeps")
                .orElseThrow(() -> new IllegalStateException("The compilation toolchain does not provide jdeps"));
        List<String> arguments = new ArrayList<>(List.of("--list-deps", "--no-recursive",
                "--multi-release", parameters.getRelease().get().toString()));
        List<Path> lookup = new ArrayList<>(classpath);
        parameters.getBaseClasses().forEach(entry -> lookup.add(entry.toPath()));
        lookup.addAll(classes);
        if (!lookup.isEmpty()) {
            arguments.add("--class-path");
            arguments.add(lookup.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator)));
        }
        classes.forEach(path -> arguments.add(path.toString()));
        StringWriter output = new StringWriter();
        StringWriter errors = new StringWriter();
        int result = jdeps.run(new PrintWriter(output), new PrintWriter(errors), arguments.toArray(new String[0]));
        if (result != 0) {
            violations.add("Platform module dependency analysis failed.");
            if (!output.toString().trim().isEmpty()) {
                violations.add(output.toString().trim());
            }
            if (!errors.toString().trim().isEmpty()) {
                violations.add(errors.toString().trim());
            }
            return Set.of();
        }
        ModuleFinder system = ModuleFinder.ofSystem();
        Set<String> requirements = new TreeSet<>();
        for (String line : output.toString().split("\\R")) {
            String module = line.trim().split("/", 2)[0];
            if (!module.equals("java.base") && system.find(module).isPresent()) {
                requirements.add(module);
            }
        }
        return requirements;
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
