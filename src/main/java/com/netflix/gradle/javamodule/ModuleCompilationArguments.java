/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import java.util.ArrayList;
import java.util.List;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.compile.CompileOptions;
import org.gradle.process.CommandLineArgumentProvider;

public abstract class ModuleCompilationArguments implements CommandLineArgumentProvider {
    @Input
    public abstract Property<String> getModuleName();

    @Nested
    public abstract Property<CompileOptions> getCompilationOptions();

    @Classpath
    public abstract ConfigurableFileCollection getCompiledClasses();

    @Override
    public List<String> asArguments() {
        var arguments = new ArrayList<>(getCompilationOptions().get().getAllCompilerArgs());
        arguments.addAll(List.of("-proc:none", "--patch-module",
                getModuleName().get() + "=" + getCompiledClasses().getAsPath()));
        return arguments;
    }
}
