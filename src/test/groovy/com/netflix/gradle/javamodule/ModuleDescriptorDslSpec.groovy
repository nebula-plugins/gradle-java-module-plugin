/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jspecify.annotations.NullMarked

import java.util.jar.JarFile

@NullMarked
class ModuleDescriptorDslSpec extends PluginFixture {
    def 'the descriptor DSL expresses every directive without replacing dependency requirements'() {
        given:
        library()
        module('dependency', '1.0', 'fixture.dependency')
        append('build.gradle', '''
            repositories { maven { url = uri('repo') } }
            dependencies { api 'fixture:dependency:1.0' }
            java {
                modularity {
                    descriptor {
                        requires('java.sql')
                        requires('java.logging') { transitive = true; staticPhase = true }
                        exports('sample.api') {
                            to('java.logging', 'java.base')
                            to('java.logging')
                        }
                        opens('sample.internal') { to('java.base') }
                        uses('sample.api.Service')
                        provides('sample.api.Service') { providers.add('sample.internal.Implementation') }
                    }
                }
            }
        ''')

        when:
        run('jar')
        def descriptor = compiledDescriptor()

        then:
        descriptor.requires().find { it.name() == 'fixture.dependency' }.modifiers()*.name() == ['TRANSITIVE']
        descriptor.requires().find { it.name() == 'java.sql' }.modifiers().empty
        descriptor.requires().find { it.name() == 'java.logging' }.modifiers()*.name().toSet() == ['STATIC', 'TRANSITIVE'].toSet()
        descriptor.exports().size() == 1
        descriptor.exports().first().targets() == ['java.logging', 'java.base'].toSet()
        descriptor.opens().first().targets() == ['java.base'].toSet()
        descriptor.uses() == ['sample.api.Service'].toSet()
        descriptor.provides().first().providers() == ['sample.internal.Implementation']
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable {
            it.manifest.mainAttributes.getValue('Add-Uses') == null
        }
        run('jar').output.contains('Configuration cache entry reused')

        when:
        append('build.gradle', '\njava.modularity.inferModulePath = false\n')
        run('jar')

        then:
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable {
            it.manifest.mainAttributes.getValue('Add-Uses') == null && it.getEntry('module-info.class') == null
        }
    }

    def 'Kotlin DSL configures managed nested properties'() {
        given:
        library()
        assert file('build.gradle').delete()
        write('build.gradle.kts', '''
            plugins {
                `java-library`
                id("com.netflix.nebula.java-module")
            }
            group = "com.example"
            version = "1.0"
            java {
                modularity {
                    descriptor {
                        requires("java.logging") { transitive = true; staticPhase = true }
                        exports("sample.api") {
                            to("java.logging", "java.base")
                            to("java.logging")
                        }
                        opens("sample.internal") { to("java.base") }
                        uses("sample.api.Service")
                        provides("sample.api.Service") {
                            providers.add("sample.internal.Implementation")
                        }
                    }
                }
            }
        ''')

        when:
        run('jar')

        then:
        compiledDescriptor().requires().find { it.name() == 'java.logging' }.modifiers()*.name().toSet() == ['STATIC', 'TRANSITIVE'].toSet()
        compiledDescriptor().exports().size() == 1
        compiledDescriptor().exports().find { it.source() == 'sample.api' }.targets() == ['java.logging', 'java.base'].toSet()
        compiledDescriptor().opens().first().targets() == ['java.base'].toSet()
        compiledDescriptor().provides().size() == 1
        run('jar').output.contains('Configuration cache entry reused')
    }

    def 'service files supply providers without declaring service uses'() {
        given:
        library()
        write('src/main/resources/META-INF/services/sample.api.Service', '''
            # Providers work on both the classpath and module path.
            sample.internal.Implementation # default
            sample.internal.Implementation
        ''')

        when:
        run('jar')

        then:
        compiledDescriptor().exports()*.source().toSet() == ['sample.api', 'sample.internal'].toSet()
        compiledDescriptor().provides().first().providers() == ['sample.internal.Implementation']
        compiledDescriptor().uses().empty
        run('jar').output.contains('Configuration cache entry reused')
    }

    def 'exportsNone generates a descriptor without exports'() {
        given:
        library()
        append('build.gradle', '''
            java.modularity.descriptor {
                exportsNone()
            }
        ''')

        when:
        run('jar')

        then:
        compiledDescriptor().exports().empty
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getEntry('module-info.class') != null && jar.entries().toList()*.name.any { it.startsWith('sample/api/') }
        }
        run('jar').output.contains('Configuration cache entry reused')
    }

    def 'exportsNone cannot be combined with declared exports'() {
        given:
        library()
        append('build.gradle', '''
            java.modularity.descriptor {
                exportsNone()
                exports('sample.api')
            }
        ''')

        when:
        run('jar')

        then:
        def failure = thrown(org.gradle.testkit.runner.UnexpectedBuildFailure)
        failure.buildResult.output.contains('exportsNone() cannot be combined with declared exports: [sample.api]')
    }

    def 'explicit providers add to service files for generation and updates'() {
        given:
        library()
        write('src/main/java/sample/api/OtherService.java', 'package sample.api; public interface OtherService {}')
        write('src/main/java/sample/internal/OtherImplementation.java', '''
            package sample.internal;
            public class OtherImplementation implements sample.api.Service, sample.api.OtherService {}
        ''')
        write('src/main/resources/META-INF/services/sample.api.Service', '''
            # Existing classpath providers remain available.
            sample.internal.Implementation
            sample.internal.Implementation # duplicate
        ''')
        append('build.gradle', '''
            java.modularity.descriptor {
                uses('sample.api.Service')
                provides('sample.api.Service') {
                    providers.add('sample.internal.OtherImplementation')
                }
                provides('sample.api.OtherService') {
                    providers.add('sample.internal.OtherImplementation')
                }
            }
        ''')

        when:
        run('jar')

        then:
        compiledDescriptor().provides().collectEntries { [(it.service()): it.providers()] } == [
            'sample.api.Service': ['sample.internal.Implementation', 'sample.internal.OtherImplementation'],
            'sample.api.OtherService': ['sample.internal.OtherImplementation']
        ]
        compiledDescriptor().uses() == ['sample.api.Service'].toSet()
        run('jar').output.contains('Configuration cache entry reused')

        when:
        run('updateModuleInfo')

        then:
        file('src/main/java/module-info.java').text.contains(
            'provides sample.api.Service with sample.internal.Implementation, sample.internal.OtherImplementation;')
        file('src/main/java/module-info.java').text.contains(
            'provides sample.api.OtherService with sample.internal.OtherImplementation;')
        file('src/main/java/module-info.java').text.contains('uses sample.api.Service;')
    }

    def 'service files retain resource producer dependencies and track changes'() {
        given:
        library()
        write('service-input/META-INF/services/sample.api.Service', 'sample.internal.Implementation')
        append('build.gradle', '''
            def services = tasks.register('generateServices', Copy) {
                from('service-input')
                into(layout.buildDirectory.dir('service-resources'))
            }
            sourceSets.main.resources.srcDir(services)
        ''')

        when:
        def generated = run('generateModuleInfo')

        then:
        generated.task(':generateServices').outcome == TaskOutcome.SUCCESS
        file('build/generated/sources/module-info/main/module-info.java').text.contains(
            'provides sample.api.Service with sample.internal.Implementation;')

        when:
        def replay = run('generateModuleInfo')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateServices').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE

        when:
        write('src/main/java/sample/internal/OtherImplementation.java', '''
            package sample.internal;
            public class OtherImplementation implements sample.api.Service {}
        ''')
        write('service-input/META-INF/services/sample.api.Service', '''
            sample.internal.Implementation
            sample.internal.OtherImplementation
        ''')
        def changed = run('generateModuleInfo')

        then:
        changed.output.contains('Configuration cache entry reused')
        changed.task(':generateServices').outcome == TaskOutcome.SUCCESS
        changed.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/generated/sources/module-info/main/module-info.java').text.contains(
            'provides sample.api.Service with sample.internal.Implementation, sample.internal.OtherImplementation;')
    }

    def 'export conventions compose through provider backed task inputs'() {
        given:
        library()
        write('exported-packages.txt', '')
        append('build.gradle', '''
            def selected = providers.fileContents(layout.projectDirectory.file('exported-packages.txt')).asText.map {
                it.readLines().findAll { !it.blank }
            }
            tasks.withType(com.netflix.gradle.javamodule.GenerateModuleInfo).configureEach {
                exports.putAll(selected.map { packages -> packages.collectEntries { [(it): [] as Set] } })
            }
        ''')

        when:
        run('jar')

        then:
        compiledDescriptor().exports()*.source().toSet() == ['sample.api', 'sample.internal'].toSet()

        when:
        write('exported-packages.txt', 'sample.api\n')
        def selected = run('jar')

        then:
        selected.output.contains('Configuration cache entry reused')
        compiledDescriptor().exports()*.source() == ['sample.api']

        when:
        write('exported-packages.txt', '')
        def defaults = run('jar')

        then:
        defaults.output.contains('Configuration cache entry reused')
        compiledDescriptor().exports()*.source().toSet() == ['sample.api', 'sample.internal'].toSet()

        when:
        write('exported-packages.txt', 'sample.api\n')
        run('updateModuleInfo')

        then:
        file('src/main/java/module-info.java').text.contains('exports sample.api;')
        !file('src/main/java/module-info.java').text.contains('exports sample.internal;')
    }

    def 'readiness can be required through a provider backed boolean: #change'() {
        given:
        library()
        append('build.gradle', """
            tasks.named('generateModuleInfo') {
                failOnUnready = providers.gradleProperty('strict').map { true }.orElse(false)
            }
        """)
        run('generateModuleInfo', '-Pstrict')
        append('build.gradle', '\n' + change + '\n')

        when:
        def lenient = run('generateModuleInfo')

        then:
        lenient.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        !file('build/generated/sources/module-info/main/module-info.java').exists()

        when:
        def required = failing('generateModuleInfo', '-Pstrict')

        then:
        required.output.contains('Module descriptor is required but the project is not ready')
        !file('build/generated/sources/module-info/main/module-info.java').exists()

        where:
        change << [
            "java.modularity.descriptor.requires('missing.system.module')",
            "tasks.named('compileJava') { options.release = 8 }",
            'java.modularity.inferModulePath = false'
        ]
    }

    def 'a source compilation failure prevents updating the checked in descriptor'() {
        given:
        library()
        write('src/main/java/module-info.java', 'module existing.library { exports sample.api; }')
        run('updateModuleInfo')
        def source = file('src/main/java/module-info.java').text
        assert file('src/main/java/sample/api/Service.java').delete()
        assert file('src/main/java/sample/internal/Implementation.java').delete()

        when:
        def result = failing('updateModuleInfo')

        then:
        result.task(':compileJava').outcome == TaskOutcome.FAILED
        result.task(':updateModuleInfo') == null
        result.output.contains('package is empty or does not exist')
        file('src/main/java/module-info.java').text == source
    }

    def 'open modules remain strongly named without individual opens directives'() {
        given:
        library()
        append('build.gradle', '\njava.modularity.descriptor.open = true\n')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().open
        compiledDescriptor().opens().empty
    }

    def 'explicit requirements cannot override the Gradle dependency model'() {
        given:
        library()
        module('dependency', '1.0', 'fixture.dependency')
        append('build.gradle', '''
            repositories { maven { url = uri('repo') } }
            dependencies { implementation 'fixture:dependency:1.0' }
            java.modularity.descriptor.requires('fixture.dependency') { transitive = true }
        ''')

        when:
        def result = run('generateModuleInfo')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains("Explicit requirement 'fixture.dependency' is an external module")
        !file('build/generated/sources/module-info/main/module-info.java').exists()
    }

    def 'the selected compiler release validates system requirements'() {
        given:
        library()
        append('build.gradle', '''
            java.modularity.descriptor.requires('java.net.http')
            tasks.named('compileJava') { options.release = 9 }
        ''')

        expect:
        run('generateModuleInfo').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains('Module graph analysis failed')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
    }

    def 'an explicit source descriptor owns compilation but does not disable manual generation'() {
        given:
        library()
        def source = 'module existing.library { exports sample.api; }'
        write('src/main/java/module-info.java', source)
        append('build.gradle', "\njava.modularity.descriptor.requires('java.logging')\n")

        when:
        def compiled = run('jar', 'sourcesJar')

        then:
        compiled.task(':generateModuleInfo') == null
        compiled.task(':updateModuleInfo') == null
        compiledDescriptor().name() == 'existing.library'

        when:
        def generated = run('generateModuleInfo')

        then:
        generated.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        file('src/main/java/module-info.java').text == source
        file('build/generated/sources/module-info/main/module-info.java').text.contains('requires java.logging;')

        when:
        def replay = run('jar', 'sourcesJar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo') == null
        compiledDescriptor().name() == 'existing.library'
    }

    def 'updating uses the same task type and preserves source ownership across replay'() {
        given:
        library()
        def source = 'module existing.library { exports sample.api; }'
        write('src/main/java/module-info.java', source)
        append('build.gradle', '''
            java.modularity.descriptor.requires('java.logging')
            assert tasks.named('generateModuleInfo').get().class == tasks.named('updateModuleInfo').get().class
        ''')
        def sibling = file('src/main/java/sample/api/Service.java').text

        when:
        def updated = run('updateModuleInfo')
        def replacement = file('src/main/java/module-info.java').text

        then:
        updated.task(':generateModuleInfo') == null
        updated.task(':compileJava').outcome == TaskOutcome.SUCCESS
        replacement.contains('module com.example.library')
        replacement.contains('requires java.logging;')
        file('src/main/java/sample/api/Service.java').text == sibling

        when:
        def replay = run('updateModuleInfo')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':updateModuleInfo').outcome == TaskOutcome.SUCCESS

        when:
        def compiled = run('jar')

        then:
        compiled.task(':generateModuleInfo') == null
        compiledDescriptor().name() == 'com.example.library'
    }

    def 'an unsuccessful update preserves the previous descriptor and other sources: #change'() {
        given:
        library()
        write('src/main/java/module-info.java', 'module existing.library { exports sample.api; }')
        run('updateModuleInfo')
        def source = file('src/main/java/module-info.java').text
        def sibling = file('src/main/java/sample/api/Service.java').text
        def modified = file('src/main/java/module-info.java').lastModified()
        append('build.gradle', '\n' + change + '\n')

        when:
        def result = failing('updateModuleInfo')

        then:
        result.output.contains(diagnostic)
        file('src/main/java/module-info.java').text == source
        file('src/main/java/module-info.java').lastModified() == modified
        file('src/main/java/sample/api/Service.java').text == sibling

        where:
        change                                                              | diagnostic
        "java.modularity.descriptor.requires('missing.system.module')"        | 'Module descriptor is required but the project is not ready'
        "tasks.named('compileJava') { options.release = 8 }"                  | 'modules are not supported in -source 8'
        'java.modularity.inferModulePath = false'                             | 'Module descriptor is required but the project is not ready'
        "group = 'com.class'"                                                 | 'Module descriptor is required but the project is not ready'
    }

    def 'updating follows custom source roots and can create the initial descriptor'() {
        given:
        javaProject()
        append('build.gradle', "\nsourceSets.main.java.setSrcDirs(['sources'])\n")
        write('sources/sample/api/Library.java', 'package sample.api; public class Library {}')

        when:
        run('updateModuleInfo')

        then:
        file('sources/module-info.java').text.contains('exports sample.api;')
        !file('src/main/java/module-info.java').exists()
        file('build/classes/java/main/sample/api/Library.class').isFile()
        run('jar').task(':generateModuleInfo') == null
    }

    def 'adding and removing a source descriptor changes compilation ownership without cleaning'() {
        given:
        library()
        run('jar')
        write('src/main/java/module-info.java', 'module existing.library { exports sample.api; }')

        when:
        def explicit = run('jar', 'sourcesJar')

        then:
        explicit.task(':generateModuleInfo') == null
        compiledDescriptor().name() == 'existing.library'
        new JarFile(file('build/libs/library-1.0-sources.jar')).withCloseable { jar ->
            jar.entries().findAll { it.name == 'module-info.java' }.size() == 1
        }

        when:
        assert file('src/main/java/module-info.java').delete()
        def generated = run('jar', 'sourcesJar')

        then:
        generated.task(':generateModuleInfo') != null
        compiledDescriptor().name() == 'com.example.library'
        run('jar', 'sourcesJar').output.contains('Configuration cache entry reused')
    }

    def 'named declarations and their properties remain configurable after task realization'() {
        given:
        library()
        append('build.gradle', '''
            tasks.named('generateModuleInfo').get()
            java.modularity.descriptor {
                requires('java.logging')
                requires('java.logging') {
                    transitive = providers.gradleProperty('publicLogging').map { true }.orElse(false)
                }
            }
        ''')

        when:
        run('jar')

        then:
        compiledDescriptor().requires().find { it.name() == 'java.logging' }.modifiers().empty

        when:
        run('jar', '-PpublicLogging')

        then:
        compiledDescriptor().requires().find { it.name() == 'java.logging' }.modifiers()*.name() == ['TRANSITIVE']
        run('jar', '-PpublicLogging').output.contains('Configuration cache entry reused')
    }

    def 'help and ordinary compilation do not realize the update task'() {
        given:
        library()
        append('build.gradle', "\ntasks.named('updateModuleInfo') { throw new GradleException('update realized') }\n")

        expect:
        run('help').task(':help').outcome == TaskOutcome.SUCCESS
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
    }

    private void library() {
        javaProject()
        append('build.gradle', '\njava.withSourcesJar()\n')
        write('src/main/java/sample/api/Service.java', 'package sample.api; public interface Service {}')
        write('src/main/java/sample/internal/Implementation.java', '''
            package sample.internal;
            public class Implementation implements sample.api.Service {}
        ''')
    }

    private def failing(String... tasks) {
        GradleRunner.create().withProjectDir(directory).withPluginClasspath()
            .withArguments((tasks.toList() + ['--configuration-cache', '--configuration-cache-problems=fail',
                '-Dorg.gradle.unsafe.isolated-projects=true', '--no-watch-fs',
                "-Dorg.gradle.java.home=${System.getProperty('java.home')}", '--max-workers=2', '--stacktrace'])
                .collect { it.toString() })
            .buildAndFail()
    }
}
