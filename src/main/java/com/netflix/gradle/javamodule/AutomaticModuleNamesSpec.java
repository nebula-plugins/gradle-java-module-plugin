/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.util.List;
import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.Task;
import org.gradle.api.artifacts.ComponentMetadataRule;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.plugins.JavaPluginExtension;

public abstract class AutomaticModuleNamesSpec {
    private final DependencyHandler dependencies;
    private final ConfigurationContainer configurations;
    private final JavaPluginExtension java;

    @Inject
    public AutomaticModuleNamesSpec(DependencyHandler dependencies, ConfigurationContainer configurations,
            JavaPluginExtension java) {
        this.dependencies = dependencies;
        this.configurations = configurations;
        this.java = java;
    }

    @Inject
    protected abstract ObjectFactory getObjects();

    /** Adds the JDK's filename-derived name for matching dependency versions. */
    public void add(String notation) {
        correction(notation, AutomaticModuleNameRule.Add.class);
    }

    /** Removes automatic module names for matching dependency versions. */
    public void strip(String notation) {
        correction(notation, AutomaticModuleNameRule.Strip.class);
    }

    /**
     * Adds producer dependencies for module-name analysis of the supplied configuration.
     * Gradle does not infer these dependencies from external artifact transform parameters.
     */
    public Action<Task> configureTask(Configuration configuration) {
        return task -> {
            var requirements = getObjects().fileCollection();
            requirements.from(AutomaticModuleNameTransform.requirements(getObjects(), configuration));
            java.getSourceSets().configureEach(sourceSet -> {
                if (sourceSet.getRuntimeClasspathConfigurationName().equals(configuration.getName())) {
                    requirements.from(AutomaticModuleNameTransform.requirements(getObjects(),
                            configurations.getByName(sourceSet.getCompileClasspathConfigurationName())));
                }
            });
            task.dependsOn(java.getModularity().getInferModulePath().map(infer -> infer ? requirements : List.of()));
        };
    }

    private void correction(String notation, Class<? extends ComponentMetadataRule> rule) {
        var dependency = dependencies.create(notation);
        if (!(dependency instanceof ExternalModuleDependency module) || module.getGroup() == null
                || module.getVersion() == null || !module.getArtifacts().isEmpty()) {
            throw new InvalidUserDataException("Invalid automatic module name correction '" + notation
                    + "'. Expected group:name:version without a classifier or extension.");
        }
        dependencies.getComponents().withModule(module.getGroup() + ":" + module.getName(), rule,
                parameters -> parameters.params(module.getVersion()));
    }
}
