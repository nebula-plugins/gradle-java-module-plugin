/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javaaccess;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;

final class JavaAccessMetadata {
    static final String RESOURCE = "META-INF/com.netflix.module.ModuleRuntimeAccess.properties";
    static final String EXPORTS = "add-exports";
    static final String OPENS = "add-opens";
    static final String NATIVE_ACCESS = "enable-native-access";
    static final String FINAL_FIELD_MUTATION = "enable-final-field-mutation";
    private static final List<String> OPTIONS = List.of(EXPORTS, OPENS, NATIVE_ACCESS, FINAL_FIELD_MUTATION);

    private final Map<String, Set<String>> values = new LinkedHashMap<>();

    JavaAccessMetadata() {
        OPTIONS.forEach(option -> values.put(option, new TreeSet<>()));
    }

    static JavaAccessMetadata read(File container) {
        try {
            if (container.isDirectory()) {
                var resource = container.toPath().resolve(RESOURCE);
                if (Files.exists(resource)) {
                    try (var input = Files.newInputStream(resource)) {
                        return read(input);
                    }
                }
            } else if (container.isFile() && (container.getName().endsWith(".jar") || container.getName().endsWith(".zip"))) {
                try (var jar = new JarFile(container)) {
                    var entry = jar.getJarEntry(RESOURCE);
                    if (entry != null) {
                        try (var input = jar.getInputStream(entry)) {
                            return read(input);
                        }
                    }
                }
            }
            return new JavaAccessMetadata();
        } catch (IOException exception) {
            throw new UncheckedIOException("Cannot read module runtime access metadata from " + container, exception);
        }
    }

    private static JavaAccessMetadata read(InputStream input) throws IOException {
        var properties = new Properties();
        properties.load(input);
        var access = new JavaAccessMetadata();
        for (var option : properties.stringPropertyNames()) {
            if (!OPTIONS.contains(option)) {
                throw new IllegalArgumentException("Unknown module runtime access property: " + option);
            }
            var value = properties.getProperty(option).strip();
            if (!value.isEmpty()) {
                Arrays.stream(value.split("\\s+")).forEach(operand -> access.add(option, operand));
            }
        }
        return access;
    }

    static JavaAccessMetadata parseArguments(Iterable<String> arguments) {
        var access = new JavaAccessMetadata();
        var iterator = arguments.iterator();
        while (iterator.hasNext()) {
            var argument = iterator.next();
            if (!argument.startsWith("--")) {
                continue;
            }
            int equals = argument.indexOf('=');
            var option = argument.substring(2, equals < 0 ? argument.length() : equals);
            if (!OPTIONS.contains(option)) {
                continue;
            }
            String operand;
            if (equals >= 0) {
                operand = argument.substring(equals + 1);
            } else if (iterator.hasNext()) {
                operand = iterator.next();
            } else {
                throw new IllegalArgumentException(argument + " requires an operand");
            }
            access.add(option, operand);
        }
        return access;
    }

    private void add(String option, String operand) {
        if (option.equals(EXPORTS) || option.equals(OPENS)) {
            int slash = operand.indexOf('/');
            int equals = operand.indexOf('=');
            if (slash <= 0 || equals <= slash + 1 || equals == operand.length() - 1) {
                throw new IllegalArgumentException("Invalid module package access: " + operand);
            }
            var source = operand.substring(0, slash);
            var packageName = operand.substring(slash + 1, equals);
            for (var target : operand.substring(equals + 1).split(",", -1)) {
                values.get(option).add(new JavaAccessSpec.PackageAccess(source, packageName, target).operand());
            }
        } else {
            for (var module : operand.split(",", -1)) {
                JavaAccessSpec.requireRecipient(module);
                values.get(option).add(module);
            }
        }
    }

    void add(JavaAccessMetadata other) {
        OPTIONS.forEach(option -> values.get(option).addAll(other.values.get(option)));
    }

    List<String> arguments(boolean runtime) {
        var arguments = new ArrayList<String>();
        values.get(EXPORTS).forEach(value -> arguments.add("--" + EXPORTS + "=" + value));
        if (runtime) {
            values.get(OPENS).forEach(value -> arguments.add("--" + OPENS + "=" + value));
            for (var option : List.of(NATIVE_ACCESS, FINAL_FIELD_MUTATION)) {
                if (!values.get(option).isEmpty()) {
                    arguments.add("--" + option + "=" + String.join(",", values.get(option)));
                }
            }
        }
        return arguments;
    }

    List<String> missingFrom(JavaAccessMetadata granted, Set<String> moduleNames) {
        var missing = new JavaAccessMetadata();
        for (var option : OPTIONS) {
            for (var value : values.get(option)) {
                String recipient = value.substring(value.lastIndexOf('=') + 1);
                if (moduleNames.contains(recipient) && !granted.values.get(option).contains(value)) {
                    missing.values.get(option).add(value);
                }
            }
        }
        return missing.arguments(true);
    }
}
