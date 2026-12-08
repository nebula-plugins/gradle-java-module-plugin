/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.io.IOException;
import java.lang.module.FindException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

final class ModulePathInventory {
    private ModulePathInventory() {
    }

    static Inventory inspect(List<Path> classpath, Map<Path, String> identities, String moduleName,
            Set<String> sourcePackages) throws IOException {
        Map<Path, ModuleDescriptor> descriptors = new LinkedHashMap<>();
        Map<String, Path> names = new TreeMap<>();
        Map<String, String> packages = new TreeMap<>();
        sourcePackages.forEach(name -> packages.put(name, moduleName + " (project sources)"));
        List<String> violations = new ArrayList<>();
        for (Path entry : classpath) {
            String identity = identities.getOrDefault(entry, entry.toString());
            if (!Files.exists(entry)) {
                continue;
            }
            if ((Files.isDirectory(entry) && !Files.isRegularFile(entry.resolve("module-info.class")))
                    || (!Files.isDirectory(entry) && !entry.getFileName().toString().endsWith(".jar"))) {
                violations.add("Classpath entry is not a named module: " + identity);
                continue;
            }
            try {
                // A finder over the whole path can silently shadow duplicate module names.
                ModuleFinder finder = ModuleFinder.of(entry);
                for (ModuleReference reference : finder.findAll()) {
                    ModuleDescriptor descriptor = reference.descriptor();
                    if (descriptor.isAutomatic()) {
                        try (JarFile jar = new JarFile(entry.toFile())) {
                            Manifest manifest = jar.getManifest();
                            if (manifest == null || manifest.getMainAttributes().getValue("Automatic-Module-Name") == null) {
                                violations.add("Classpath entry is not a named module (missing Automatic-Module-Name): "
                                        + identity);
                                continue;
                            }
                        }
                    }
                    descriptors.put(entry, descriptor);
                    if (descriptor.name().equals(moduleName)) {
                        violations.add("Dependency has the project's module name: " + identity);
                    }
                    Path previous = names.putIfAbsent(descriptor.name(), entry);
                    if (previous != null) {
                        violations.add("Duplicate module name '" + descriptor.name() + "': " + previous + " and " + entry);
                    }
                    String owner = descriptor.name() + " (" + entry + ")";
                    for (String name : new TreeSet<>(descriptor.packages())) {
                        String existing = packages.putIfAbsent(name, owner);
                        if (existing != null) {
                            violations.add("Split package '" + name + "': " + existing + " and " + owner);
                        }
                    }
                }
            } catch (FindException invalidModule) {
                violations.add("Cannot discover module for " + identity + ": " + invalidModule.getMessage());
            }
        }
        return new Inventory(descriptors, violations);
    }

    static final class Inventory {
        private final Map<Path, ModuleDescriptor> descriptors;
        private final List<String> violations;

        Inventory(Map<Path, ModuleDescriptor> descriptors, List<String> violations) {
            this.descriptors = descriptors;
            this.violations = violations;
        }

        Map<Path, ModuleDescriptor> descriptors() {
            return descriptors;
        }

        List<String> violations() {
            return violations;
        }
    }
}
