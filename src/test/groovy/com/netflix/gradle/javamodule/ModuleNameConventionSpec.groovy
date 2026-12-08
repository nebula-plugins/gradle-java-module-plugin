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
class ModuleNameConventionSpec extends PluginFixture {
    def 'application descriptor and manifest share the coordinate convention [application first: #applicationFirst]'() {
        given:
        write('settings.gradle', "rootProject.name = 'spectator-ext-jvm'")
        def plugins = applicationFirst
            ? "id 'application'; id 'com.netflix.nebula.java-module'"
            : "id 'com.netflix.nebula.java-module'; id 'application'"
        write('build.gradle', """
            plugins { ${plugins} }
            group = 'com.netflix.spectator'
            version = '1.0'
            application {
                mainClass = 'sample.Main'
                applicationName = 'launcher'
            }
            assert extensions.findByName('javaModule') == null
            assert application.mainModule.get() == 'com.netflix.spectator.ext.jvm'
        """)
        mainSource()

        when:
        def result = run(':run', ':installDist')

        then:
        result.output.contains('application-module=com.netflix.spectator.ext.jvm')
        compiledDescriptor().name() == 'com.netflix.spectator.ext.jvm'
        new JarFile(file('build/libs/spectator-ext-jvm-1.0.jar')).withCloseable { jar ->
            jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == 'com.netflix.spectator.ext.jvm'
        }
        file('build/install/launcher/bin/launcher').text.contains('com.netflix.spectator.ext.jvm/sample.Main')

        when:
        def replay = run(':run', ':installDist')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('application-module=com.netflix.spectator.ext.jvm')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':startScripts').outcome == TaskOutcome.UP_TO_DATE

        where:
        applicationFirst << [false, true]
    }

    def 'explicit application configuration overrides only its launch convention [before plugin: #before]'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        if (before) {
            write('build.gradle', '''
                plugins {
                    id 'application'
                    id 'com.netflix.nebula.java-module' apply false
                }
                application.mainModule = 'other.entry'
                apply plugin: 'com.netflix.nebula.java-module'
            ''')
        } else {
            write('build.gradle', '''
                plugins {
                    id 'com.netflix.nebula.java-module'
                    id 'application'
                }
                application.mainModule = 'other.entry'
            ''')
        }
        append('build.gradle', '''
            group = 'com.example'
            version = '1.0'
            assert application.mainModule.get() == 'other.entry'
            tasks.named('run') { throw new GradleException('run task was realized') }
        ''')
        mainSource()

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'com.example.library'
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == 'com.example.library'
        }
        run(':jar').output.contains('Configuration cache entry reused')

        where:
        before << [false, true]
    }

    def 'application naming does not realize generation packaging or launch tasks'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        write('build.gradle', '''
            plugins {
                id 'application'
                id 'com.netflix.nebula.java-module'
            }
            group = 'com.example'
            ['generateModuleInfo', 'jar', 'run', 'startScripts'].each { name ->
                tasks.named(name) { throw new GradleException('unneeded task was realized') }
            }
            assert application.mainModule.get() == 'com.example.library'
        ''')

        expect:
        run('help').task(':help').outcome == TaskOutcome.SUCCESS
        run('help').output.contains('Configuration cache entry reused')
    }

    private void mainSource() {
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) {
                    System.out.println("application-module=" + Main.class.getModule().getName());
                }
            }
        ''')
    }
}
