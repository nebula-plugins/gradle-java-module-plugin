/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javaaccess;

import com.netflix.gradle.internal.JavaModuleIdentity;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import javax.inject.Inject;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.problems.ProblemGroup;
import org.gradle.api.problems.ProblemId;
import org.gradle.api.problems.Problems;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.internal.jvm.JavaModuleDetector;
import org.gradle.process.CommandLineArgumentProvider;

public abstract class JavaAccessArguments implements CommandLineArgumentProvider {
    private static final ProblemId MISSING_ACCESS = ProblemId.create("missing-runtime-access", "Missing module runtime access",
            ProblemGroup.create("com.netflix.nebula.java-module", "Java modules"));

    public JavaAccessArguments() {
        getDeclaredArguments().convention(List.of());
        getRuntime().convention(true);
        getClasspathRecipient().convention("");
        getJavaVersion().convention(Runtime.version().feature());
    }

    static JavaAccessArguments getOrCreate(List<CommandLineArgumentProvider> providers, ObjectFactory objects) {
        for (var provider : providers) {
            if (provider instanceof JavaAccessArguments arguments) {
                return arguments;
            }
        }
        var arguments = objects.newInstance(JavaAccessArguments.class);
        providers.add(arguments);
        return arguments;
    }

    @Internal
    public abstract ConfigurableFileCollection getClasspath();

    @Internal
    public abstract ConfigurableFileCollection getProjectOutputs();

    @Internal
    public abstract ListProperty<String> getDeclaredArguments();

    @Internal
    public abstract Property<Boolean> getRuntime();

    @Internal
    public abstract Property<Integer> getJavaVersion();

    @Input
    public abstract Property<String> getClasspathRecipient();

    @Inject
    protected abstract JavaModuleDetector getJavaModuleDetector();

    @Inject
    protected abstract Problems getProblems();

    @Input
    public List<String> getArguments() {
        var granted = JavaAccessMetadata.parseArguments(getDeclaredArguments().get());
        var projectOutputs = getProjectOutputs().getFiles();
        for (var entry : getClasspath()) {
            if (projectOutputs.contains(entry)) {
                granted.add(JavaAccessMetadata.read(entry));
            }
        }
        return granted.arguments(getRuntime().get());
    }

    @Override
    public Iterable<String> asArguments() {
        String recipient = getClasspathRecipient().get();
        if (getRuntime().get() || recipient.isEmpty()) {
            return getArguments();
        }
        var recipients = new TreeSet<String>();
        recipients.add(recipient);
        var projectOutputs = getProjectOutputs().getFiles();
        for (var entry : getClasspath()) {
            if (projectOutputs.contains(entry) && entry.exists()) {
                JavaModuleIdentity.explicitName(entry, getJavaVersion().get()).ifPresent(recipients::add);
            }
        }
        return getArguments().stream().map(argument -> {
            int equals = argument.lastIndexOf('=');
            String target = argument.substring(equals + 1);
            return recipients.contains(target) ? argument.substring(0, equals + 1) + "ALL-UNNAMED" : argument;
        }).toList();
    }

    public CommandLineArgumentProvider forModuleCompilation() {
        return new ModuleArguments(this);
    }

    private record ModuleArguments(JavaAccessArguments access) implements CommandLineArgumentProvider {
        @Nested
        public JavaAccessArguments getAccess() {
            return access;
        }

        @Override
        public Iterable<String> asArguments() {
            return access.getArguments();
        }
    }

    void check(String taskPath, Iterable<String> arguments) {
        // Infer at execution time: Gradle's filtered collections are not configuration-cache serializable.
        check(taskPath, arguments, getJavaModuleDetector().inferModulePath(true, getClasspath()));
    }

    public void check(String taskPath, Iterable<String> arguments, FileCollection modulePath) {
        var granted = JavaAccessMetadata.parseArguments(arguments);
        var moduleNames = new TreeSet<String>();
        for (var entry : modulePath) {
            moduleNames.add(JavaModuleIdentity.read(entry, getJavaVersion().get()));
        }
        var violations = new ArrayList<String>();
        for (var entry : getClasspath()) {
            var missing = JavaAccessMetadata.read(entry).missingFrom(granted, moduleNames);
            if (!missing.isEmpty()) {
                violations.add("  " + entry + " requires:\n    " + String.join("\n    ", missing));
            }
        }
        if (!violations.isEmpty()) {
            String details = String.join("\n", violations);
            String solution = "Authorize this access in the consuming build's javaAccess configuration.";
            throw getProblems().getReporter().throwing(new GradleException(
                    "Unsatisfied module runtime access requirements for " + taskPath + ":\n" + details + "\n" + solution),
                    MISSING_ACCESS, spec -> spec
                            .contextualLabel("Unsatisfied module runtime access requirements for " + taskPath)
                            .details(details)
                            .solution(solution));
        }
    }
}
