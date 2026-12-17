/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import javax.inject.Inject;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.work.DisableCachingByDefault;

@DisableCachingByDefault(because = "Like Jar, not worth caching")
public abstract class ModuleTestJar extends Jar {
    public ModuleTestJar() {
        from(getProjectClasses().getElements().map(entries -> entries.stream().map(location -> {
            var entry = location.getAsFile();
            return entry.getName().endsWith(".jar") ? getArchives().zipTree(entry) : entry;
        }).toList()), spec -> spec.exclude("module-info.class", "META-INF/versions/**/module-info.class"));
    }

    @Classpath
    public abstract ConfigurableFileCollection getProjectClasses();

    @Inject
    protected abstract ArchiveOperations getArchives();

}
