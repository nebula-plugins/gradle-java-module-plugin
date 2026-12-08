/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.Nullable;

final class ModuleNames {
    private static final Pattern NUMERIC_SUFFIX = Pattern.compile("([A-Za-z])-(\\d)");

    private ModuleNames() {
    }

    static String fromCoordinates(String group, String artifact) {
        String namespace = normalize(group);
        String name = normalize(NUMERIC_SUFFIX.matcher(artifact).replaceAll("$1$2"));
        if (namespace.isEmpty()) {
            return name;
        }
        if (name.isEmpty()) {
            return namespace;
        }
        String[] groupParts = namespace.split("\\.");
        String[] artifactParts = name.split("\\.");
        for (int overlap = Math.min(groupParts.length, artifactParts.length); overlap > 0; overlap--) {
            if (Arrays.equals(groupParts, groupParts.length - overlap, groupParts.length, artifactParts, 0, overlap)) {
                String suffix = String.join(".", Arrays.copyOfRange(artifactParts, overlap, artifactParts.length));
                return suffix.isEmpty() ? namespace : namespace + "." + suffix;
            }
        }
        return namespace + "." + name;
    }

    static @Nullable String fromArtifactPath(Path path) {
        // Transforms cannot obtain component coordinates: https://github.com/gradle/gradle/issues/11831
        // Follow repository path conventions, as JakartaEeMigrationTransform does for artifact matching.
        int count = path.getNameCount();
        if (count >= 7 && path.getName(count - 7).toString().equals("modules-2")
                && path.getName(count - 6).toString().equals("files-2.1")) {
            return fromCoordinates(path.getName(count - 5).toString(), path.getName(count - 4).toString());
        }
        for (int index = count - 6; index >= 0; index--) {
            if (path.getName(index).toString().equals(".m2")
                    && path.getName(index + 1).toString().equals("repository")) {
                String group = StreamSupport.stream(path.subpath(index + 2, count - 3).spliterator(), false)
                        .map(Path::toString).collect(Collectors.joining("."));
                return fromCoordinates(group, path.getName(count - 3).toString());
            }
        }
        return null;
    }

    private static String normalize(String name) {
        return name.replaceAll("[^A-Za-z0-9]+", ".").replaceAll("^\\.+|\\.+$", "");
    }
}
