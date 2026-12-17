/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.io.File;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.gradle.api.GradleException;
import org.gradle.api.Named;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.FileCollectionDependency;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ComponentSelector;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentSelector;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.ResolvedVariantResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.attributes.AttributeContainer;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.tasks.SourceSet;
import org.jspecify.annotations.Nullable;

final class DependencyInputs {
    private DependencyInputs() {
    }

    static void wire(Project project, SourceSet sourceSet, ConfigurableFileCollection classpath,
            ConfigurableFileCollection runtimeClasspath, ListProperty<ModuleRequirement> requirements,
            ListProperty<String> violations) {
        var configurations = project.getConfigurations();
        Configuration compile = configurations.getByName(sourceSet.getCompileClasspathConfigurationName());
        Configuration api = configurations.findByName(sourceSet.getApiElementsConfigurationName());
        Configuration runtime = configurations.getByName(sourceSet.getRuntimeClasspathConfigurationName());
        var scopes = project.provider(() -> scopes(compile, api, runtime));
        var resolution = compile.getIncoming().getResolutionResult();
        var edges = resolution.getRootComponent().zip(resolution.getRootVariant(), (root, variant) -> {
            List<Edge> result = new ArrayList<>();
            for (var dependency : root.getDependenciesForVariant(variant)) {
                if (dependency.isConstraint()) {
                    continue;
                }
                if (dependency instanceof UnresolvedDependencyResult unresolved) {
                    throw new GradleException("Cannot resolve " + unresolved.getAttempted().getDisplayName(),
                            unresolved.getFailure());
                }
                ResolvedDependencyResult resolved = (ResolvedDependencyResult) dependency;
                result.add(new Edge(key(resolved.getRequested()), variant(resolved.getResolvedVariant())));
            }
            return result;
        });
        var context = edges.zip(scopes, Context::new);
        ObjectFactory objects = project.getObjects();
        var artifacts = compile.getIncoming().artifactView(view -> view.getAttributes().attribute(
                LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.class, LibraryElements.JAR)))
                .getArtifacts();
        classpath.from(artifacts.getArtifactFiles());
        runtimeClasspath.setFrom(runtime.getIncoming().artifactView(view -> view.getAttributes().attribute(
                LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.class, LibraryElements.JAR)))
                .getFiles());
        var projection = artifacts.getResolvedArtifacts()
                .zip(context, (resolved, metadata) -> project(objects, resolved, metadata));

        requirements.set(projection.map(Projection::requirements));
        violations.set(projection.map(Projection::violations));
    }

    private static Scopes scopes(Configuration compile, @Nullable Configuration api, Configuration runtime) {
        List<String> violations = new ArrayList<>();
        Set<Key> compileKeys = keys(compile, violations);
        Set<Key> apiKeys = api == null ? Set.of() : keys(api, violations);
        Set<Key> runtimeKeys = keys(runtime, violations);
        return new Scopes(compileKeys, apiKeys, runtimeKeys, files(compile), api == null ? Set.of() : files(api), files(runtime),
                violations.stream().distinct().sorted().toList());
    }

    private static Set<Key> keys(Configuration configuration, List<String> violations) {
        Set<Key> keys = new HashSet<>();
        for (Dependency dependency : configuration.getAllDependencies()) {
            if (dependency instanceof ModuleDependency module) {
                if (module.getTargetConfiguration() != null || !module.getArtifacts().isEmpty()) {
                    violations.add("Explicit target configurations and dependency artifacts need additional mapping: "
                            + dependency.getName());
                }
                keys.add(key(module));
            } else if (!(dependency instanceof FileCollectionDependency)) {
                violations.add("Unsupported dependency declaration: " + dependency.getName());
            }
        }
        return Set.copyOf(keys);
    }

    private static Set<String> files(Configuration configuration) {
        return configuration.getAllDependencies().withType(FileCollectionDependency.class).stream()
                .flatMap(dependency -> dependency.getFiles().getFiles().stream())
                .map(File::getAbsolutePath).collect(Collectors.toUnmodifiableSet());
    }

    private static Projection project(ObjectFactory objects, Set<ResolvedArtifactResult> artifacts, Context context) {
        var scopes = context.scopes();
        List<String> violations = new ArrayList<>(scopes.violations());
        Map<Key, Set<Variant>> selections = new LinkedHashMap<>();
        context.edges().forEach(edge -> selections.computeIfAbsent(edge.requested(), ignored -> new HashSet<>())
                .add(edge.selected()));
        selections.forEach((requested, variants) -> {
            if (variants.size() > 1) {
                violations.add("A dependency declaration selects multiple variants and cannot be mapped unambiguously: "
                        + requested.identity());
            }
        });

        List<ModuleRequirement> requirements = new ArrayList<>();
        for (var artifact : artifacts) {
            Variant selected = variant(artifact.getVariant());
            List<Edge> roots = context.edges().stream()
                    .filter(edge -> scopes.compile().contains(edge.requested()) && edge.selected().matches(selected))
                    .toList();
            boolean fileDependency = scopes.compileFiles().contains(artifact.getFile().getAbsolutePath());
            if (roots.isEmpty() && !fileDependency) {
                var owner = artifact.getVariant().getOwner();
                if (!(owner instanceof ModuleComponentIdentifier) && !(owner instanceof ProjectComponentIdentifier)) {
                    violations.add("Cannot map file dependency to its declaration roles: "
                            + owner.getDisplayName());
                }
                continue;
            }

            boolean transitive = roots.stream().anyMatch(edge -> scopes.api().contains(edge.requested()))
                    || scopes.apiFiles().contains(artifact.getFile().getAbsolutePath());
            boolean runtime = roots.stream().anyMatch(edge -> scopes.runtime().contains(edge.requested()))
                    || scopes.runtimeFiles().contains(artifact.getFile().getAbsolutePath());
            Set<String> modifiers = new TreeSet<>();
            if (transitive) {
                modifiers.add("transitive");
            }
            if (!runtime) {
                modifiers.add("static");
            }
            ModuleRequirement requirement = objects.newInstance(ModuleRequirement.class);
            requirement.getIdentity().set(selected.component() + " " + selected.capabilities()
                    + " " + selected.attributes() + " " + artifact.getFile().getName());
            requirement.getArtifacts().from(artifact.getFile());
            requirement.getModifiers().set(modifiers);
            requirements.add(requirement);
        }
        requirements.sort(Comparator.comparing(requirement -> requirement.getIdentity().get()));
        return new Projection(requirements, violations.stream().distinct().sorted().toList());
    }

    // Versions are selected by the compile graph, not by resolving each declaration role separately.
    private static Key key(ModuleDependency dependency) {
        String identity = dependency instanceof ProjectDependency project
                ? "project:" + project.getPath() : "module:" + dependency.getGroup() + ":" + dependency.getName();
        return new Key(identity, attributes(dependency.getAttributes(), false),
                dependency.getCapabilitySelectors().stream().map(selector -> selector.getDisplayName()).sorted().toList());
    }

    private static Key key(ComponentSelector selector) {
        String identity;
        if (selector instanceof ModuleComponentSelector module) {
            identity = "module:" + module.getGroup() + ":" + module.getModule();
        } else if (selector instanceof ProjectComponentSelector project) {
            identity = "project:" + project.getProjectPath();
        } else {
            throw new IllegalArgumentException("Unsupported dependency selector: " + selector);
        }
        return new Key(identity, attributes(selector.getAttributes(), false),
                selector.getCapabilitySelectors().stream().map(capability -> capability.getDisplayName()).sorted().toList());
    }

    private static Variant variant(ResolvedVariantResult variant) {
        return new Variant(identity(variant.getOwner()), attributes(variant.getAttributes(), true),
                variant.getCapabilities().stream()
                        .map(capability -> capability.getGroup() + ":" + capability.getName() + ":" + capability.getVersion())
                        .sorted().toList());
    }

    private static String identity(ComponentIdentifier component) {
        if (component instanceof ModuleComponentIdentifier module) {
            return "module:" + module.getGroup() + ":" + module.getModule() + ":" + module.getVersion();
        }
        if (component instanceof ProjectComponentIdentifier project) {
            return "project:" + project.getBuildTreePath();
        }
        return component.getDisplayName();
    }

    private static Map<String, String> attributes(AttributeContainer attributes, boolean artifactVariant) {
        Map<String, String> values = new TreeMap<>();
        for (var attribute : attributes.keySet()) {
            // Secondary classes-directory artifacts and the primary JAR represent the same dependency variant.
            if (artifactVariant && (attribute.getName().equals("org.gradle.libraryelements")
                    || attribute.getName().equals("artifactType"))) {
                continue;
            }
            Object value = attributes.getAttribute(attribute);
            values.put(attribute.getName(), value instanceof Named named ? named.getName() : String.valueOf(value));
        }
        return values;
    }

    private record Key(String identity, Map<String, String> attributes, List<String> capabilities) implements Serializable {
    }

    private record Variant(String component, Map<String, String> attributes, List<String> capabilities)
            implements Serializable {
        boolean matches(Variant artifact) {
            return component.equals(artifact.component()) && capabilities.equals(artifact.capabilities())
                    && attributes.entrySet().stream()
                            .allMatch(entry -> entry.getValue().equals(artifact.attributes().get(entry.getKey())));
        }
    }

    private record Edge(Key requested, Variant selected) implements Serializable {
    }

    private record Scopes(Set<Key> compile, Set<Key> api, Set<Key> runtime, Set<String> compileFiles,
            Set<String> apiFiles, Set<String> runtimeFiles, List<String> violations) implements Serializable {
    }

    private record Context(List<Edge> edges, Scopes scopes) {
    }

    private record Projection(List<ModuleRequirement> requirements, List<String> violations) {
    }
}
