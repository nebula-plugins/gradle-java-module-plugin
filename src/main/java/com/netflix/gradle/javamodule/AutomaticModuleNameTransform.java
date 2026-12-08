/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Locale;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.logging.Logging;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.work.DisableCachingByDefault;

@DisableCachingByDefault(because = "Coordinate naming depends on the artifact's absolute repository path.")
public abstract class AutomaticModuleNameTransform implements TransformAction<TransformParameters.None> {
    @InputArtifact
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        var input = getInputArtifact().get().getAsFile();
        try (var jar = new JarFile(input)) {
            Manifest manifest = jar.getManifest();
            if ((manifest != null && manifest.getMainAttributes().getValue("Automatic-Module-Name") != null)
                    || jar.getJarEntry("module-info.class") != null
                    || (jar.isMultiRelease() && jar.stream()
                            .anyMatch(entry -> entry.getName().matches("META-INF/versions/[0-9]+/module-info.class")))) {
                outputs.file(input);
                return;
            }
            String moduleName = ModuleNames.fromArtifactPath(input.toPath());
            if (moduleName == null) {
                outputs.file(input);
                return;
            }
            Manifest named = manifest == null ? new Manifest() : new Manifest(manifest);
            removeSignatureAttributes(named);
            named.getMainAttributes().putIfAbsent(Attributes.Name.MANIFEST_VERSION, "1.0");
            named.getMainAttributes().putValue("Automatic-Module-Name", moduleName);
            var output = outputs.file(input.getName());
            try (var archive = ZipFile.builder().setFile(input).get();
                    var stream = new ZipArchiveOutputStream(output)) {
                if (jar.getComment() != null) {
                    stream.setComment(jar.getComment());
                }
                var header = new ZipArchiveEntry(JarFile.MANIFEST_NAME);
                header.setTime(0);
                stream.putArchiveEntry(header);
                named.write(stream);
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
            throw new UncheckedIOException("Cannot add a module name to " + input, failure);
        }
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
