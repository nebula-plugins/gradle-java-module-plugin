/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.netflix.gradle.internal.JavaModuleIdentity;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import javax.inject.Inject;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.internal.jvm.JavaModuleDetector;
import org.gradle.process.CommandLineArgumentProvider;

public abstract class ModuleTestArguments implements CommandLineArgumentProvider {
    @Classpath
    public abstract ConfigurableFileCollection getModuleJar();

    @Classpath
    public abstract ConfigurableFileCollection getRuntimeClasspath();

    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    @Internal
    public abstract Property<Integer> getJavaVersion();

    @Inject
    protected abstract JavaModuleDetector getJavaModuleDetector();

    private Optional<String> moduleName() {
        if (getModuleJar().isEmpty() || !getModuleJar().getSingleFile().isFile()) {
            return Optional.empty();
        }
        return JavaModuleIdentity.explicitName(getModuleJar().getSingleFile(), getJavaVersion().get());
    }

    @Internal
    public FileCollection getModulePath() {
        return getJavaModuleDetector().inferModulePath(true, getRuntimeClasspath()).plus(getModuleJar());
    }

    @Input
    public List<String> getModules() {
        if (moduleName().isEmpty()) {
            return List.of();
        }
        var modules = new TreeSet<String>();
        for (var entry : getModulePath()) {
            modules.add(JavaModuleIdentity.read(entry, getJavaVersion().get()));
        }
        return List.copyOf(modules);
    }

    @Override
    public List<String> asArguments() {
        var modules = getModules();
        if (modules.isEmpty()) {
            return List.of();
        }
        // Test-only libraries stay on Gradle's classpath; only the production path and white-box module are rooted.
        var arguments = new ArrayList<>(List.of("--module-path", getModulePath().getAsPath()));
        arguments.addAll(ModuleArguments.moduleArguments(getModulePath().getFiles(), "", getJavaVersion().get(),
                !getClasspath().minus(getModulePath()).isEmpty()));
        return arguments;
    }
}
