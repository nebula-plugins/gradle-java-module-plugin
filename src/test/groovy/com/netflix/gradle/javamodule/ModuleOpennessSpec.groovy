/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import java.lang.module.ModuleDescriptor
import java.util.jar.JarFile
import org.gradle.testkit.runner.TaskOutcome
import org.jspecify.annotations.NullMarked

@NullMarked
class ModuleOpennessSpec extends PluginFixture {
    def 'provider-backed package opens replace default openness without recompiling sources'() {
        given:
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
        write('src/main/java/sample/internal/Implementation.java', 'package sample.internal; class Implementation {}')
        write('opened-packages.txt', '')
        append('build.gradle', '''
            def selected = providers.fileContents(layout.projectDirectory.file('opened-packages.txt')).asText.map {
                it.readLines().findAll { !it.blank }
            }
            tasks.withType(com.netflix.gradle.javamodule.GenerateModuleInfo).configureEach {
                opens.putAll(selected.map { packages -> packages.collectEntries { [(it): ['java.base'] as Set] } })
            }
        ''')
        run('jar')
        assert compiledDescriptor().open

        when:
        write('opened-packages.txt', 'sample.internal\n')
        def restricted = run('jar')

        then:
        restricted.output.contains('Configuration cache entry reused')
        restricted.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        !compiledDescriptor().open
        compiledDescriptor().opens().first().source() == 'sample.internal'
        compiledDescriptor().opens().first().targets() == ['java.base'].toSet()

        when:
        write('opened-packages.txt', '')
        def restored = run('jar')

        then:
        restored.output.contains('Configuration cache entry reused')
        restored.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        compiledDescriptor().open
        compiledDescriptor().opens().empty

        when:
        run('updateModuleInfo')

        then:
        file('src/main/java/module-info.java').text.startsWith('open module com.example.library {')
    }

    def 'modules preserve reflective access unless explicitly restricted [#dsl: #mode]'() {
        given:
        javaProject()
        append('settings.gradle', "\ninclude 'consumer'\n")
        def declaration = [
            'default': '',
            'closed': 'open = false',
            'qualified': 'opens("sample.internal") { to("fixture.consumer") }',
            'unqualified': 'opens("sample.internal")',
            'other recipient': 'opens("sample.internal") { to("java.base") }',
            'registered': 'opens.register("sample.internal") { to("fixture.consumer") }',
            'checked in': ''
        ][mode]
        if (dsl == 'Kotlin') {
            assert file('build.gradle').delete()
            write('build.gradle.kts', """
                plugins {
                    `java-library`
                    id("com.netflix.nebula.java-module")
                }
                group = "com.example"
                version = "1.0"
                java.modularity.descriptor {
                    exports("sample.api")
                    ${declaration}
                }
            """)
        } else {
            append('build.gradle', """
                java.modularity.descriptor {
                    exports("sample.api")
                    ${declaration}
                }
            """)
        }
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
        write('src/main/java/sample/internal/Secret.java', '''
            package sample.internal;
            final class Secret {
                private static final String VALUE = "reflection preserved";
            }
        ''')
        if (mode == 'checked in') {
            write('src/main/java/module-info.java', 'module com.example.library { exports sample.api; }')
        }
        write('consumer/build.gradle', '''
            plugins { id 'application' }
            dependencies { implementation project(':') }
            application {
                mainModule = 'fixture.consumer'
                mainClass = 'consumer.Main'
            }
        ''')
        write('consumer/src/main/java/module-info.java', '''
            module fixture.consumer { requires com.example.library; }
        ''')
        write('consumer/src/main/java/consumer/Main.java', '''
            package consumer;
            public class Main {
                public static void main(String[] args) throws Exception {
                    var type = Class.forName("sample.internal.Secret");
                    var field = type.getDeclaredField("VALUE");
                    boolean accessible = field.trySetAccessible();
                    System.out.println("ACCESS=" + accessible);
                    if (accessible) {
                        System.out.println("VALUE=" + field.get(null));
                    }
                }
            }
        ''')

        when:
        def result = run(':jar', ':consumer:run')
        def descriptor = compiledDescriptor()

        then:
        descriptor.name() == 'com.example.library'
        descriptor.open == expectedOpen
        descriptor.exports()*.source() == ['sample.api']
        descriptor.opens().empty == (expectedOpen || mode in ['closed', 'checked in'])
        result.output.contains("ACCESS=${accessible}")
        result.output.contains('VALUE=reflection preserved') == accessible
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getInputStream(jar.getEntry('module-info.class')).withCloseable {
                ModuleDescriptor.read(it) == descriptor
            }
        }
        if (mode == 'checked in') {
            assert result.task(':generateModuleInfo') == null
            assert file('src/main/java/module-info.java').text == 'module com.example.library { exports sample.api; }'
        }

        when:
        def replay = run(':jar', ':consumer:run')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':jar').outcome == TaskOutcome.UP_TO_DATE
        replay.output.contains("ACCESS=${accessible}")

        where:
        [dsl, mode, expectedOpen, accessible] << ['Groovy', 'Kotlin'].collectMany { dsl ->
            [
                [dsl, 'default', true, true],
                [dsl, 'closed', false, false],
                [dsl, 'qualified', false, true],
                [dsl, 'unqualified', false, true],
                [dsl, 'other recipient', false, false],
                [dsl, 'registered', false, true],
                [dsl, 'checked in', false, false]
            ]
        }
    }
}
