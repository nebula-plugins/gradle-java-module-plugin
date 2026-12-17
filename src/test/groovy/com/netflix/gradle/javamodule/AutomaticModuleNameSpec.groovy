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
import org.jspecify.annotations.Nullable

import java.lang.module.ModuleFinder
import java.util.jar.JarFile

@NullMarked
class AutomaticModuleNameSpec extends PluginFixture {
    def 'unready projects publish a stable coordinate based automatic name: #group:#artifact'() {
        given:
        library()
        write('settings.gradle', "rootProject.name = '${artifact}'")
        append('build.gradle', "\ngroup = '${group}'\ntasks.compileJava.options.release = 8\n")

        when:
        run(':jar')
        def archive = file("build/libs/${artifact}-1.0.jar")
        def descriptor = ModuleFinder.of(archive.toPath()).findAll().first().descriptor()

        then:
        automaticName(archive) == expected
        descriptor.automatic
        descriptor.name() == expected
        !file('build/classes/module-info/module-info.class').exists()

        when:
        def replay = run(':jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':jar').outcome == TaskOutcome.UP_TO_DATE

        where:
        group                  | artifact            | expected
        'com.example'          | 'library'           | 'com.example.library'
        'com.netflix.spectator' | 'spectator-ext-jvm' | 'com.netflix.spectator.ext.jvm'
        'javax.annotation'     | 'jsr-275'           | 'javax.annotation.jsr275'
    }

    def 'the coordinate name remains stable across descriptor readiness changes'() {
        given:
        library()
        append('build.gradle', '''
            if (providers.gradleProperty('legacy').isPresent()) {
                tasks.compileJava.options.release = 8
            }
        ''')

        when:
        run(':jar', '-Plegacy')

        then:
        automaticName() == 'com.example.library'
        !file('build/classes/module-info/module-info.class').exists()

        when:
        run(':jar')

        then:
        automaticName() == 'com.example.library'
        compiledDescriptor().name() == 'com.example.library'

        when:
        run(':jar', '-Plegacy')

        then:
        automaticName() == 'com.example.library'
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'configured manifest names are retained [before plugin: #before, key: #key]'() {
        given:
        library()
        def manifest = """
            tasks.named('jar', Jar) {
                manifest.attributes('${key}': providers.provider { 'existing.library' })
            }
        """
        if (before) {
            write('build.gradle', '''
                plugins {
                    id 'java-library'
                    id 'com.netflix.nebula.java-module' apply false
                }
                group = 'com.example'
                version = '1.0'
            ''' + manifest + "\napply plugin: 'com.netflix.nebula.java-module'\n")
        } else {
            append('build.gradle', manifest)
        }
        append('build.gradle', '\ntasks.compileJava.options.release = 8\n')

        expect:
        run(':jar').task(':jar').outcome == TaskOutcome.SUCCESS
        automaticName() == 'existing.library'
        run(':jar').output.contains('Configuration cache entry reused')

        where:
        before | key
        true   | 'Automatic-Module-Name'
        true   | 'automatic-module-name'
        false  | 'Automatic-Module-Name'
        false  | 'automatic-module-name'
    }

    def 'names in imported manifests are retained'() {
        given:
        library()
        write('existing.mf', 'Manifest-Version: 1.0\nAutomatic-Module-Name: imported.library\n\n')
        append('build.gradle', '''
            tasks.compileJava.options.release = 8
            tasks.named('jar', Jar) { manifest.from('existing.mf') }
        ''')

        expect:
        run(':jar').task(':jar').outcome == TaskOutcome.SUCCESS
        automaticName() == 'imported.library'
    }

    def 'existing explicit descriptors take precedence over the manifest default'() {
        given:
        library()
        write('src/main/java/module-info.java', 'module existing.library { exports sample.api; }')

        when:
        run(':jar')
        def archive = file('build/libs/library-1.0.jar')
        def descriptor = ModuleFinder.of(archive.toPath()).findAll().first().descriptor()

        then:
        automaticName() == 'com.example.library'
        descriptor.name() == 'existing.library'
        !descriptor.automatic
    }

    def 'descriptor generation does not realize the jar task'() {
        given:
        library()
        append('build.gradle', '''
            tasks.named('jar') { throw new GradleException('jar task was realized') }
        ''')

        expect:
        run(':generateModuleInfo').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
    }

    def 'sources jars do not receive automatic module names'() {
        given:
        library()
        append('build.gradle', '\njava.withSourcesJar()\n')

        when:
        run(':sourcesJar')

        then:
        automaticName(file('build/libs/library-1.0-sources.jar')) == null
        !file('build/libs/library-1.0.jar').exists()
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }

    private @Nullable String automaticName(File archive = file('build/libs/library-1.0.jar')) {
        new JarFile(archive).withCloseable { it.manifest.mainAttributes.getValue('Automatic-Module-Name') }
    }
}
