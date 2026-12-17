/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import org.gradle.api.artifacts.transform.CacheableTransform;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Classpath;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ModuleVisitor;
import org.objectweb.asm.Opcodes;

@CacheableTransform
public abstract class ModuleRequirementsTransform implements TransformAction<TransformParameters.None> {
    @InputArtifact
    @Classpath
    public abstract Provider<FileSystemLocation> getInputArtifact();

    @Override
    public void transform(TransformOutputs outputs) {
        var input = getInputArtifact().get().getAsFile();
        Map<Integer, Set<String>> versions = new TreeMap<>();
        try {
            if (input.isDirectory()) {
                var descriptor = input.toPath().resolve("module-info.class");
                if (Files.isRegularFile(descriptor)) {
                    try (var stream = Files.newInputStream(descriptor)) {
                        versions.put(0, requires(stream));
                    }
                }
            } else {
                try (var jar = new JarFile(input, false)) {
                    var entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        var entry = entries.nextElement();
                        String name = entry.getName();
                        int version;
                        if (name.equals("module-info.class")) {
                            version = 0;
                        } else if (jar.isMultiRelease() && name.matches("META-INF/versions/[0-9]+/module-info.class")) {
                            version = Integer.parseInt(name.split("/")[2]);
                            if (version < 9) {
                                continue;
                            }
                        } else {
                            continue;
                        }
                        try (var stream = jar.getInputStream(entry)) {
                            versions.put(version, requires(stream));
                        }
                    }
                }
            }
            if (!versions.isEmpty()) {
                // Retain each descriptor version so consumers can select it without re-reading the JAR.
                var lines = versions.entrySet().stream()
                        .map(entry -> entry.getKey() + "=" + String.join(",", entry.getValue())).toList();
                Files.write(outputs.file("requires.properties").toPath(), lines);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read module requirements from " + input, failure);
        }
    }

    private static Set<String> requires(InputStream input) throws IOException {
        Set<String> names = new TreeSet<>();
        new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public ModuleVisitor visitModule(String name, int access, @Nullable String version) {
                return new ModuleVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitRequire(String module, int modifiers, @Nullable String requiredVersion) {
                        names.add(module);
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return names;
    }
}
