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
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.transform.CacheableTransform;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.artifacts.type.ArtifactTypeDefinition;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.java.TargetJvmVersion;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.logging.Logging;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;

@CacheableTransform
public abstract class AutomaticModuleNameTransform implements TransformAction<AutomaticModuleNameTransform.Parameters> {
    private static final Attribute<Boolean> NORMALIZED = Attribute.of("com.netflix.nebula.automatic-module-name-normalized", Boolean.class);
    private static final Attribute<String> CONTEXT = Attribute.of("com.netflix.nebula.automatic-module-name-context", String.class);
    private static final String ORIGINAL = "original";
    private static final String REQUIREMENTS = "java-module-requirements";

    public interface Parameters extends TransformParameters {
        @Input
        Property<String> getAction();

        @Input
        Property<Integer> getJavaVersion();

        @InputFiles
        @PathSensitive(PathSensitivity.NONE)
        ConfigurableFileCollection getRequirements();
    }

    @InputArtifact
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    static void configure(Project project) {
        var dependencies = project.getDependencies();
        dependencies.getArtifactTypes().maybeCreate(ArtifactTypeDefinition.JAR_TYPE).getAttributes()
                .attribute(NORMALIZED, false).attribute(CONTEXT, ORIGINAL)
                .attribute(AutomaticModuleNameRule.ACTION, AutomaticModuleNameRule.INFER);
        for (var type : List.of(ArtifactTypeDefinition.JAR_TYPE, ArtifactTypeDefinition.DIRECTORY_TYPE, "java-classes-directory")) {
            dependencies.registerTransform(ModuleRequirementsTransform.class, spec -> {
                spec.getFrom().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, type)
                        .attribute(NORMALIZED, false).attribute(CONTEXT, ORIGINAL);
                spec.getTo().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, REQUIREMENTS)
                        .attribute(NORMALIZED, false).attribute(CONTEXT, ORIGINAL);
            });
        }
        var java = project.getExtensions().getByType(JavaPluginExtension.class);
        var defaultVersion = java.getToolchain().getLanguageVersion().map(version -> version.asInt())
                .orElse(Runtime.version().feature());
        Map<String, ConfigurableFileCollection> requirements = new LinkedHashMap<>();
        var configurations = project.getConfigurations();
        configurations.configureEach(configuration -> {
            if (!configuration.isCanBeResolved()) {
                return;
            }
            String context = configuration.getName();
            // A legacy configuration can become consumable-only after its creation callbacks run.
            configuration.withDependencies(ignored -> {
                if (configuration.isCanBeResolved()) {
                    configuration.getAttributes().attribute(NORMALIZED, true).attribute(CONTEXT, context);
                }
            });
            var inputs = requirements.computeIfAbsent(context, ignored -> project.getObjects().fileCollection());
            inputs.from(requirements(project.getObjects(), configuration));
            var version = project.provider(() -> configuration.getAttributes()
                    .getAttribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE)).orElse(defaultVersion);
            for (var action : List.of(AutomaticModuleNameRule.INFER, AutomaticModuleNameRule.ADD, AutomaticModuleNameRule.STRIP)) {
                dependencies.registerTransform(AutomaticModuleNameTransform.class, spec -> {
                    spec.getFrom().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE)
                            .attribute(NORMALIZED, false).attribute(CONTEXT, ORIGINAL)
                            .attribute(AutomaticModuleNameRule.ACTION, action);
                    spec.getTo().attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE)
                            .attribute(NORMALIZED, true).attribute(CONTEXT, context);
                    spec.getParameters().getAction().set(action);
                    spec.getParameters().getJavaVersion().set(version);
                    if (action.equals(AutomaticModuleNameRule.INFER)) {
                        spec.getParameters().getRequirements().from(java.getModularity().getInferModulePath()
                                .map(infer -> infer ? inputs : List.of()));
                    }
                });
            }
        });
        java.getSourceSets().configureEach(sourceSet -> {
            // A compile-only module can cause a generated descriptor to require a runtime dependency by name.
            var runtime = requirements.computeIfAbsent(sourceSet.getRuntimeClasspathConfigurationName(),
                    ignored -> project.getObjects().fileCollection());
            runtime.from(requirements(project.getObjects(), configurations.getByName(sourceSet.getCompileClasspathConfigurationName())));
        });
    }

    static FileCollection requirements(ObjectFactory objects, Configuration configuration) {
        // This view shares the selected graph but must never consume the naming transform's outputs.
        return configuration.getIncoming().artifactView(view -> view.getAttributes()
                .attribute(NORMALIZED, false).attribute(CONTEXT, ORIGINAL)
                .attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, REQUIREMENTS)
                .attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                        objects.named(LibraryElements.class, LibraryElements.JAR))).getFiles();
    }

    @Override
    public void transform(TransformOutputs outputs) {
        var input = getInputArtifact().get().getAsFile();
        String action = getParameters().getAction().get();
        try (var jar = new JarFile(input, false)) {
            // Do not interpret the descriptor: it may target a newer JDK than Gradle, including in a multi-release JAR.
            if (jar.stream().anyMatch(entry -> entry.getName().equals("module-info.class")
                    || entry.getName().matches("META-INF/versions/[0-9]+/module-info.class"))) {
                outputs.file(input);
                return;
            }
            Manifest manifest = jar.getManifest();
            String existing = manifest == null ? null : manifest.getMainAttributes().getValue("Automatic-Module-Name");
            if ((!action.equals(AutomaticModuleNameRule.STRIP) && existing != null)
                    || (action.equals(AutomaticModuleNameRule.STRIP) && existing == null)
                    || (action.equals(AutomaticModuleNameRule.INFER)
                            && !requiredNames().contains(JavaModuleIdentity.implicitName(input)))) {
                outputs.file(input);
                return;
            }
            Manifest corrected = manifest == null ? new Manifest() : new Manifest(manifest);
            removeSignatureAttributes(corrected);
            corrected.getMainAttributes().putIfAbsent(Attributes.Name.MANIFEST_VERSION, "1.0");
            if (!action.equals(AutomaticModuleNameRule.STRIP)) {
                String name = ModuleFinder.of(input.toPath()).findAll().iterator().next().descriptor().name();
                corrected.getMainAttributes().putValue("Automatic-Module-Name", name);
            } else {
                corrected.getMainAttributes().remove(new Attributes.Name("Automatic-Module-Name"));
            }
            var output = outputs.file(input.getName());
            try (var archive = ZipFile.builder().setFile(input).get();
                    var stream = new ZipArchiveOutputStream(output)) {
                if (jar.getComment() != null) {
                    stream.setComment(jar.getComment());
                }
                var header = new ZipArchiveEntry(JarFile.MANIFEST_NAME);
                header.setTime(0);
                stream.putArchiveEntry(header);
                corrected.write(stream);
                stream.closeArchiveEntry();
                archive.copyRawEntries(stream, entry -> {
                    String name = entry.getName();
                    if (signature(name)) {
                        Logging.getLogger(AutomaticModuleNameTransform.class)
                                .info("Removed cryptographic signature file {} from {}", name, input);
                        return false;
                    }
                    return !name.equalsIgnoreCase(JarFile.MANIFEST_NAME);
                });
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot correct the automatic module name of " + input, failure);
        }
    }

    private Set<String> requiredNames() throws IOException {
        Set<String> names = new HashSet<>();
        int javaVersion = getParameters().getJavaVersion().get();
        if (javaVersion < 9) {
            return names;
        }
        for (var file : getParameters().getRequirements()) {
            var versions = new Properties();
            try (var reader = Files.newBufferedReader(file.toPath())) {
                versions.load(reader);
            }
            int selected = versions.stringPropertyNames().stream().mapToInt(Integer::parseInt)
                    .filter(version -> version <= javaVersion).max().orElse(-1);
            String requires = versions.getProperty(Integer.toString(selected), "");
            if (!requires.isEmpty()) {
                names.addAll(List.of(requires.split(",")));
            }
        }
        return names;
    }

    private static void removeSignatureAttributes(Manifest manifest) {
        manifest.getMainAttributes().remove(Attributes.Name.SIGNATURE_VERSION);
        manifest.getEntries().values().removeIf(attributes -> {
            boolean removedDigests = attributes.keySet().removeIf(key ->
                    key.toString().toUpperCase(Locale.ROOT).endsWith("-DIGEST"));
            return removedDigests && attributes.isEmpty();
        });
    }

    private static boolean signature(String path) {
        String name = path.toUpperCase(Locale.ROOT);
        if (!name.startsWith("META-INF/") || name.indexOf('/', "META-INF/".length()) >= 0) {
            return false;
        }
        return name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC")
                || name.startsWith("META-INF/SIG-");
    }
}
