/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.internal;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Optional;
import java.util.jar.JarFile;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ModuleVisitor;
import org.objectweb.asm.Opcodes;

public final class JavaModuleIdentity {
    private JavaModuleIdentity() {}

    public static String read(File entry, int javaVersion) {
        try {
            if (entry.isDirectory()) {
                try (var input = Files.newInputStream(entry.toPath().resolve("module-info.class"))) {
                    return descriptorName(input);
                }
            }
            try (var jar = new JarFile(entry, false, JarFile.OPEN_READ, Runtime.Version.parse(Integer.toString(javaVersion)))) {
                var descriptor = jar.getJarEntry("module-info.class");
                if (descriptor != null) {
                    try (var input = jar.getInputStream(descriptor)) {
                        return descriptorName(input);
                    }
                }
                var manifest = jar.getManifest();
                var automaticName = manifest == null ? null : manifest.getMainAttributes().getValue("Automatic-Module-Name");
                if (automaticName != null) {
                    return automaticName;
                }
                // A descriptor above the consumer's Java version leaves an automatic module on Gradle's module path.
                String name = entry.getName().replaceFirst("\\.jar$", "").split("-\\d+(\\.|$)", 2)[0]
                        .replaceAll("[^A-Za-z0-9]", ".").replaceAll("\\.+", ".").replaceAll("^\\.|\\.$", "");
                return ModuleDescriptor.newAutomaticModule(name).build().name();
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read module identity from " + entry, failure);
        }
    }

    public static Optional<String> explicitName(File entry, int javaVersion) {
        try (var jar = new JarFile(entry, false, JarFile.OPEN_READ, Runtime.Version.parse(Integer.toString(javaVersion)))) {
            var descriptor = jar.getJarEntry("module-info.class");
            if (descriptor == null) {
                return Optional.empty();
            }
            try (var input = jar.getInputStream(descriptor)) {
                return Optional.of(descriptorName(input));
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read explicit module identity from " + entry, failure);
        }
    }

    private static String descriptorName(InputStream input) throws IOException {
        var names = new ArrayList<String>(1);
        // ModuleDescriptor.read rejects newer class versions even when only the identity is needed.
        new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public @Nullable ModuleVisitor visitModule(String name, int access, @Nullable String version) {
                names.add(name);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (names.size() != 1) {
            throw new IllegalArgumentException("module-info.class must contain a module declaration");
        }
        return names.get(0);
    }
}
