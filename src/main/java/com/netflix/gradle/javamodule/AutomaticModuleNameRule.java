/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import javax.inject.Inject;
import org.gradle.api.InvalidUserDataException;
import org.gradle.api.artifacts.CacheableRule;
import org.gradle.api.artifacts.ComponentMetadataContext;
import org.gradle.api.artifacts.ComponentMetadataRule;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.DefaultVersionComparator;
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.DefaultVersionSelectorScheme;
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionParser;
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionSelector;

/** Version-scoped corrections to automatic module names in dependency JARs. */
public abstract class AutomaticModuleNameRule implements ComponentMetadataRule {
    public static final Attribute<String> ACTION = Attribute.of("com.netflix.nebula.automatic-module-name-action", String.class);
    static final String ADD = "add";
    static final String STRIP = "strip";
    static final String INFER = "infer";

    private final VersionSelector versions;
    private final String action;

    protected AutomaticModuleNameRule(String versions, String action) {
        this.versions = new DefaultVersionSelectorScheme(new DefaultVersionComparator(), new VersionParser()).parseSelector(versions);
        if (this.versions.requiresMetadata()) {
            throw new InvalidUserDataException("Automatic module name corrections require an exact version or version range, not " + versions);
        }
        this.action = action;
    }

    @Override
    public void execute(ComponentMetadataContext context) {
        if (versions.accept(context.getDetails().getId().getVersion())) {
            context.getDetails().allVariants(variant -> variant.attributes(attributes -> attributes.attribute(ACTION, action)));
        }
    }

    /** Adds the JDK's implicit automatic module name when the manifest does not already specify one. */
    @CacheableRule
    public static class Add extends AutomaticModuleNameRule {
        @Inject
        public Add(String versions) {
            super(versions, ADD);
        }
    }

    /** Removes the automatic module name, leaving the dependency on Gradle's classpath. */
    @CacheableRule
    public static class Strip extends AutomaticModuleNameRule {
        @Inject
        public Strip(String versions) {
            super(versions, STRIP);
        }
    }
}
