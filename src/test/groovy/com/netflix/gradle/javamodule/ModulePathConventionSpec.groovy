/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.gradle.testkit.runner.TaskOutcome
import org.jspecify.annotations.NullMarked

import java.util.jar.JarFile

@NullMarked
class ModulePathConventionSpec extends PluginFixture {
    def 'module path conventions control descriptor emission without dependencies: #configuration'() {
        given:
        library()
        append('build.gradle', """
            def inferModules = providers.gradleProperty('classpathOnly').map { false }.orElse(true)
            ${configuration}
        """)

        when:
        run(':jar')

        then:
        compiledDescriptor().name() == 'com.example.library'

        when:
        def disabled = run(':jar', '-PclasspathOnly')

        then:
        disabled.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text == 'disabled\nModule-path inference is disabled.\n'
        !file('build/classes/module-info/module-info.class').exists()
        !file('build/module-info/main/classes/module-info.class').exists()
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getEntry('module-info.class') == null &&
                jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == 'com.example.library'
        }
        !disabled.output.contains('Module graph analysis failed')
        !disabled.output.contains('Module descriptor withheld')

        when:
        def replay = run(':jar', '-PclasspathOnly')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE

        when:
        run(':jar')

        then:
        compiledDescriptor().name() == 'com.example.library'

        where:
        configuration << [
            'java.modularity.inferModulePath = inferModules',
            "tasks.named('compileJava') { modularity.inferModulePath = inferModules }",
            'tasks.withType(JavaCompile).configureEach { modularity.inferModulePath = inferModules }',
            "tasks.named('generateModuleInfo') { modularity.inferModulePath = inferModules }",
            "java.modularity.inferModulePath = false; tasks.named('compileJava') { modularity.inferModulePath = inferModules }"
        ]
    }

    def 'disabling inference does not suppress a checked in descriptor'() {
        given:
        library()
        write('src/main/java/module-info.java', 'module existing.library { exports sample.api; }')
        append('build.gradle', '\njava.modularity.inferModulePath = false\n')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'existing.library'
        !file('build/reports/java-module/main.txt').exists()
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }
}
