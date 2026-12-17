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

@NullMarked
class DependencyInputsSpec extends PluginFixture {
    def 'API requirements use the version selected by the compile classpath'() {
        given:
        library()
        module('shared', '1.0', 'fixture.old.shared')
        module('shared', '2.0', 'fixture.selected.shared')
        append('build.gradle', '''
            dependencies {
                api 'fixture:shared:1.0'
                implementation 'fixture:shared:2.0'
            }
        ''')

        when:
        run('jar')

        then:
        candidate().contains('requires transitive fixture.selected.shared;')
        !candidate().contains('fixture.old.shared')
        compiledDescriptor().requires()*.name().contains('fixture.selected.shared')
    }

    def 'declaration roles are preserved for #javaPlugin [module first: #moduleFirst]'() {
        given:
        library(javaPlugin)
        if (moduleFirst) {
            file('build.gradle').text = file('build.gradle').text.replace("id '${javaPlugin}'", '')
                .replace("id 'com.netflix.nebula.java-module'", "id 'com.netflix.nebula.java-module'\n    id '${javaPlugin}'")
        }
        module('implementation', '1.0', 'fixture.implementation')
        module('provided', '1.0', 'fixture.provided')
        module('runtime', '1.0', 'fixture.runtime')
        module('processor', '1.0', 'not-a-module')
        append('build.gradle', '''
            dependencies {
                implementation 'fixture:implementation:1.0'
                compileOnly 'fixture:provided:1.0'
                runtimeOnly 'fixture:runtime:1.0'
                annotationProcessor 'fixture:processor:1.0'
            }
            tasks.register('unused', JavaExec) { throw new GradleException('unused task realized') }
            configurations.resolvable('unused') { throw new GradleException('unused configuration realized') }
        ''')
        if (javaPlugin == 'java-library') {
            module('api', '1.0', 'fixture.api')
            module('provided-api', '1.0', 'fixture.provided.api')
            append('build.gradle', '''
                dependencies {
                    api 'fixture:api:1.0'
                    compileOnlyApi 'fixture:provided-api:1.0'
                }
            ''')
        }

        when:
        run('jar')
        def requirements = compiledDescriptor().requires().collectEntries { [(it.name()): it.modifiers()*.name().toSet()] }

        then:
        requirements['fixture.implementation'] == [] as Set
        requirements['fixture.provided'] == ['STATIC'] as Set
        !requirements.containsKey('fixture.runtime')
        if (javaPlugin == 'java-library') {
            assert requirements['fixture.api'] == ['TRANSITIVE'] as Set
            assert requirements['fixture.provided.api'] == ['STATIC', 'TRANSITIVE'] as Set
        }
        run('jar').output.contains('Configuration cache entry reused')

        where:
        javaPlugin     | moduleFirst
        'java'         | false
        'java'         | true
        'java-library' | false
        'java-library' | true
    }

    def 'runtime version selection is validated independently for #javaPlugin'() {
        given:
        library(javaPlugin)
        module('shared', '1.0', 'fixture.compiled')
        module('shared', '2.0', 'fixture.runtime')
        append('build.gradle', '''
            dependencies {
                implementation 'fixture:shared:1.0'
                runtimeOnly 'fixture:shared:2.0'
            }
        ''')

        expect:
        run('jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires fixture.compiled;')
        !candidate().contains('requires fixture.runtime;')
        file('build/reports/java-module/main.txt').text.contains('fixture.compiled')
        !file('build/classes/module-info/module-info.class').exists()

        where:
        javaPlugin << ['java', 'java-library']
    }

    def 'all four declaration roles are preserved'() {
        given:
        library()
        module('api', '1.0', 'fixture.api')
        module('implementation', '1.0', 'fixture.implementation')
        module('provided-api', '1.0', 'fixture.provided.api')
        module('provided', '1.0', 'fixture.provided')
        module('runtime', '1.0', 'fixture.runtime')
        append('build.gradle', '''
            dependencies {
                api 'fixture:api:1.0'
                implementation 'fixture:implementation:1.0'
                compileOnlyApi 'fixture:provided-api:1.0'
                compileOnly 'fixture:provided:1.0'
                runtimeOnly 'fixture:runtime:1.0'
            }
        ''')

        expect:
        run('jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.api;')
        candidate().contains('requires fixture.implementation;')
        candidate().contains('requires static transitive fixture.provided.api;')
        candidate().contains('requires static fixture.provided;')
        !candidate().contains('fixture.runtime')
    }

    def 'API membership follows configuration inheritance rather than bucket names for #javaPlugin'() {
        given:
        library(javaPlugin)
        module('shared', '1.0', 'fixture.shared')
        append('build.gradle', '''
            configurations {
                exported
                implementation.extendsFrom exported
                apiElements.extendsFrom exported
            }
            dependencies { exported 'fixture:shared:1.0' }
        ''')

        expect:
        run(':jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.shared;')

        where:
        javaPlugin << ['java', 'java-library']
    }

    def 'transitive artifacts do not become direct requirements'() {
        given:
        library()
        module('direct', '1.0', 'fixture.direct')
        module('indirect', '1.0', 'fixture.indirect')
        write('repo/fixture/direct/1.0/direct-1.0.pom', '''
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
            <artifactId>direct</artifactId><version>1.0</version>
            <dependencies><dependency><groupId>fixture</groupId><artifactId>indirect</artifactId>
            <version>1.0</version></dependency></dependencies></project>
        ''')
        append('build.gradle', "dependencies { api 'fixture:direct:1.0' }")

        expect:
        run(':jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.direct;')
        !candidate().contains('fixture.indirect')
    }

    def 'a runtime declaration makes a compile-only API requirement non-static'() {
        given:
        library()
        module('shared', '1.0', 'fixture.shared')
        append('build.gradle', '''
            dependencies {
                compileOnlyApi 'fixture:shared:1.0'
                runtimeOnly 'fixture:shared:1.0'
            }
        ''')

        expect:
        run(':jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.shared;')
        !candidate().contains('requires static')
    }

    def 'substitution retains the requested declaration role and producer dependency'() {
        given:
        library()
        producer()
        append('build.gradle', '''
            configurations.configureEach {
                resolutionStrategy.dependencySubstitution {
                    substitute module('fixture:legacy') using project(':dependency')
                }
            }
            dependencies { api 'fixture:legacy:1.0' }
        ''')

        when:
        def result = run(':jar')

        then:
        result.task(':dependency:compileJava').outcome == TaskOutcome.SUCCESS
        result.task(':dependency:jar').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.project;')

        when:
        def replay = run(':jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'descriptor metadata uses JARs without changing the compilation classes variant'() {
        given:
        library()
        producer()
        append('build.gradle', '''
            configurations.compileClasspath.attributes {
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements, LibraryElements.CLASSES))
            }
            dependencies { api project(':dependency') }
        ''')

        when:
        def result = run(':jar')

        then:
        result.task(':dependency:compileJava').outcome == TaskOutcome.SUCCESS
        result.task(':dependency:jar').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.project;')
    }

    def 'platform constraints select versions but do not become requirements'() {
        given:
        library()
        module('shared', '2.0', 'fixture.selected.shared')
        write('repo/fixture/bom/1.0/bom-1.0.pom', '''
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
            <artifactId>bom</artifactId><version>1.0</version><packaging>pom</packaging>
            <dependencyManagement><dependencies><dependency>
            <groupId>fixture</groupId><artifactId>shared</artifactId><version>2.0</version>
            </dependency></dependencies></dependencyManagement></project>
        ''')
        append('build.gradle', """
            dependencies {
                api platform('fixture:bom:1.0')
                api 'fixture:shared'
            }
        """)

        expect:
        run('jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.selected.shared;')
        !candidate().contains('bom')
    }

    def 'a role change invalidates generation without changing the classpath artifacts'() {
        given:
        library()
        def artifact = module('shared', '1.0', 'fixture.shared')
        def original = artifact.bytes
        append('build.gradle', """
            dependencies.add(providers.gradleProperty('role').getOrElse('implementation'), 'fixture:shared:1.0')
        """)
        run('jar')
        assert candidate().contains('requires fixture.shared;')

        when:
        def changed = run('jar', '-Prole=api')

        then:
        changed.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.shared;')
        artifact.bytes == original

        when:
        def replay = run('jar', '-Prole=api')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'file dependencies retain API and compile-only roles without graph edges'() {
        given:
        library()
        def api = module('api', '1.0', 'fixture.api')
        def provided = module('provided', '1.0', 'fixture.provided')
        append('build.gradle', """
            dependencies {
                api files('${directory.toPath().relativize(api.toPath())}')
                compileOnly files('${directory.toPath().relativize(provided.toPath())}')
            }
        """)

        expect:
        run('jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires transitive fixture.api;')
        candidate().contains('requires static fixture.provided;')
        compiledDescriptor().requires().find { it.name() == 'fixture.api' }.modifiers()*.name() == ['TRANSITIVE']
        compiledDescriptor().requires().find { it.name() == 'fixture.provided' }.modifiers()*.name() == ['STATIC']
    }

    def 'invalid dependency module metadata is a readiness violation'() {
        given:
        library()
        module('invalid', '1.0', 'not-a-module')
        append('build.gradle', "dependencies { implementation 'fixture:invalid:1.0' }")

        when:
        def result = run(':jar')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains('Cannot discover module for module:fixture:invalid:1.0')
        !file('build/classes/module-info/module-info.class').exists()
        candidate().contains('exports sample.api;')
    }

    def 'a dependency cannot have the project module name'() {
        given:
        library()
        module('shared', '1.0', 'com.example.library')
        append('build.gradle', "dependencies { implementation 'fixture:shared:1.0' }")

        when:
        def result = run(':jar')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains("Dependency has the project's module name")
        !candidate().contains('requires com.example.library;')
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'different capabilities of one project keep their own roles'() {
        given:
        library()
        producer()
        append('dependency/build.gradle', '''
            sourceSets.create('extra')
            java.registerFeature('extra') { usingSourceSet(sourceSets.extra) }
        ''')
        write('dependency/src/extra/java/module-info.java', 'module fixture.extra { exports fixture.extra; }')
        write('dependency/src/extra/java/fixture/extra/Extra.java', 'package fixture.extra; public class Extra {}')
        append('build.gradle', '''
            dependencies {
                implementation project(':dependency')
                api(project(':dependency')) { capabilities { requireFeature('extra') } }
            }
        ''')

        expect:
        run('jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        candidate().contains('requires fixture.project;')
        candidate().contains('requires transitive fixture.extra;')
    }

    private void library(String javaPlugin = 'java-library') {
        javaProject()
        file('build.gradle').text = file('build.gradle').text.replace("id 'java-library'", "id '${javaPlugin}'")
        append('build.gradle', "\nrepositories { maven { url = uri('repo') } }\n")
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }

    private void producer() {
        append('settings.gradle', "\ninclude 'dependency'\n")
        write('dependency/build.gradle', """
            plugins { id 'java-library' }
            group = 'fixture'
            version = '1.0'
        """)
        write('dependency/src/main/java/module-info.java', 'module fixture.project { exports fixture.api; }')
        write('dependency/src/main/java/fixture/api/Dependency.java', 'package fixture.api; public class Dependency {}')
    }

    private String candidate() {
        file('build/module-info/main/module-info.java').text
    }
}
