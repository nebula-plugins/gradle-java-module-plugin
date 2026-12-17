/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import java.util.jar.JarOutputStream
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.jspecify.annotations.NullMarked

@NullMarked
class ModuleArgumentsSpec extends PluginFixture {
    def 'runtime tasks resolve modules hidden behind automatic dependencies [#dsl]'() {
        given:
        write('settings.gradle', '''
            rootProject.name = 'application'
            include 'bridge', 'dependency'
        ''')
        write('dependency/build.gradle', "plugins { id 'java-library' }")
        write('dependency/src/main/java/module-info.java', 'module dependency { exports dep; }')
        write('dependency/src/main/java/dep/Library.java', '''
            package dep;
            public class Library { public static String message() { return "module resolved"; } }
        ''')
        write('bridge/build.gradle', '''
            plugins { id 'java-library' }
            dependencies { implementation project(':dependency') }
            tasks.named('jar') { manifest.attributes('Automatic-Module-Name': 'bridge') }
        ''')
        write('bridge/src/main/java/bridge/Bridge.java', '''
            package bridge;
            public class Bridge { public static String message() { return dep.Library.message(); } }
        ''')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) {
                    System.out.println(bridge.Bridge.message());
                }
            }
        ''')
        if (dsl == 'Kotlin') {
            write('build.gradle.kts', '''
                plugins {
                    application
                    id("com.netflix.nebula.java-module")
                }
                dependencies { implementation(project(":bridge")) }
                application { mainClass.set("sample.Main") }
                tasks.withType<JavaCompile>().configureEach {
                    options.compilerArgs.add("-Werror")
                }
                tasks.withType<JavaCompile>().configureEach(java.modularity.configureArguments)
                tasks.register<JavaExec>("unused") { error("unused task realized") }
                tasks.withType<JavaExec>().configureEach(java.modularity.configureArguments)
                tasks.withType<JavaExec>().configureEach(java.modularity.configureArguments)
                tasks.register<JavaExec>("probe") {
                    classpath = files(tasks.named("jar")) + configurations.runtimeClasspath.get()
                    mainModule.set("application")
                    mainClass.set("sample.Main")
                    doFirst {
                        println("ROOTS=" + jvmArgumentProviders.flatMap { it.asArguments() })
                    }
                }
            ''')
        } else {
            write('build.gradle', '''
                plugins {
                    id 'application'
                    id 'com.netflix.nebula.java-module'
                }
                dependencies { implementation project(':bridge') }
                application { mainClass = 'sample.Main' }
                tasks.withType(JavaCompile).configureEach {
                    options.compilerArgs.add('-Werror')
                }
                tasks.withType(JavaCompile).configureEach(java.modularity.configureArguments)
                tasks.register('unused', JavaExec) { throw new GradleException('unused task realized') }
                tasks.withType(JavaExec).configureEach(java.modularity.configureArguments)
                tasks.withType(JavaExec).configureEach(java.modularity.configureArguments)
                tasks.register('probe', JavaExec) {
                    classpath = files(tasks.named('jar')) + configurations.runtimeClasspath
                    mainModule = 'application'
                    mainClass = 'sample.Main'
                    doFirst { task -> println('ROOTS=' + task.jvmArgumentProviders.collectMany { it.asArguments().toList() }) }
                }
            ''')
        }

        when:
        def result = run('probe', 'run', 'startScripts')

        then:
        result.output.count('module resolved') == 2
        result.output.contains('--add-modules=bridge,dependency')
        !compiledDescriptor().requires()*.name().contains('dependency')
        !result.output.contains('--add-reads=')
        file('build/scripts/application').text.contains('--add-modules=bridge,dependency')
        file('build/scripts/application.bat').text.contains('--add-modules=bridge,dependency')
        !file('build/scripts/application').text.contains('--add-reads=')
        !file('build/scripts/application.bat').text.contains('--add-reads=')

        when:
        def replay = run('probe', 'run', 'startScripts')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.count('module resolved') == 2
        replay.task(':startScripts').outcome == TaskOutcome.UP_TO_DATE

        where:
        dsl << ['Groovy', 'Kotlin']
    }

    def 'read grants follow the compile and runtime classpaths [explicit: #explicit]'() {
        given:
        javaProject()
        module('named', '1.0', 'fixture.named')
        def legacyJar = module('legacy', '1.0', 'placeholder')
        new JarOutputStream(new FileOutputStream(legacyJar)).close()
        append('build.gradle', '''
            apply plugin: 'application'
            application.mainClass = 'sample.Main'
            dependencies { implementation files('repo/fixture/named/1.0/named-1.0.jar') }
            if (providers.gradleProperty('legacy').isPresent()) {
                dependencies { implementation files('repo/fixture/legacy/1.0/legacy-1.0.jar') }
            }
            tasks.withType(JavaCompile).configureEach {
                doFirst { task -> println(task.name + '-ARGS=' + task.options.allCompilerArgs) }
            }
        ''')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) {
                    System.out.println("classpath-readable=" + Main.class.getModule().canRead(
                        ClassLoader.getSystemClassLoader().getUnnamedModule()));
                }
            }
        ''')
        if (explicit) {
            write('src/main/java/module-info.java', '''
                module com.example.library { requires fixture.named; exports sample; }
            ''')
        }
        def compilation = explicit ? 'compileJava' : 'compileModuleInfo'

        expect:
        [false, true, false].each { legacy ->
            def tasks = ['run', 'startScripts'] + (legacy ? ['-Plegacy'] : [])
            def result = run(*tasks)
            assert result.output.contains("classpath-readable=${legacy}")
            def arguments = result.output.readLines().find { it.startsWith(compilation + '-ARGS=') }
            assert arguments != null
            assert arguments.contains('--add-reads=') == legacy
            ['library', 'library.bat'].each { script ->
                assert file('build/scripts/' + script).text.contains('--add-reads=') == legacy
            }
            def replay = run(*tasks)
            assert replay.output.contains('Configuration cache entry reused')
            assert replay.output.contains("classpath-readable=${legacy}")
            assert replay.task(':startScripts').outcome == TaskOutcome.UP_TO_DATE
        }

        where:
        explicit << [false, true]
    }

    def 'start scripts retain custom defaults and access when adding roots'() {
        given:
        javaProject()
        module('extra', '1.0', 'extra')
        write('src/main/java/sample/Main.java', 'package sample; public class Main {}')
        append('build.gradle', '''
            def access = sourceSets.create('permissions').javaAccess
            access.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            tasks.withType(CreateStartScripts).configureEach(java.modularity.configureArguments)
            tasks.register('scripts', CreateStartScripts) {
                applicationName = 'custom'
                mainModule = 'com.example.library'
                mainClass = 'sample.Main'
                classpath = files(tasks.named('jar'), 'repo/fixture/extra/1.0/extra-1.0.jar')
                outputDir = layout.buildDirectory.dir('custom-scripts').get().asFile
                defaultJvmOpts = ['-Dexisting=retained']
                access.configureAccess.execute(it)
            }
        ''')

        when:
        run('scripts')

        then:
        def script = file('build/custom-scripts/custom').text
        script.contains('-Dexisting=retained')
        script.contains('--add-opens=java.base/java.lang=ALL-UNNAMED')
        !script.contains('--add-reads=')
        script.count('--add-modules=extra') == 1
        run('scripts').output.contains('Configuration cache entry reused')

        when:
        module('extra', '1.0', 'renamed')
        def changed = run('scripts')

        then:
        changed.task(':scripts').outcome == TaskOutcome.SUCCESS
        file('build/custom-scripts/custom').text.contains('--add-modules=renamed')
        !file('build/custom-scripts/custom').text.contains('--add-modules=extra')
    }

    def 'modular tests resolve runtime-only modules'() {
        given:
        javaProject()
        module('extra', '1.0', 'extra')
        append('build.gradle', '''
            repositories { mavenCentral() }
            dependencies {
                testImplementation platform('org.junit:junit-bom:5.14.3')
                testImplementation 'org.junit.jupiter:junit-jupiter'
                testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
                testRuntimeOnly files('repo/fixture/extra/1.0/extra-1.0.jar')
            }
            tasks.withType(Test).configureEach(java.modularity.configureArguments)
            tasks.test { useJUnitPlatform() }
        ''')
        write('src/test/java/module-info.java', '''
            open module example.tests { requires org.junit.jupiter.api; }
        ''')
        write('src/test/java/testing/RootsTest.java', '''
            package testing;
            public class RootsTest {
                @org.junit.jupiter.api.Test void runtimeModuleIsResolved() {
                    org.junit.jupiter.api.Assertions.assertTrue(ModuleLayer.boot().findModule("extra").isPresent());
                }
            }
        ''')

        expect:
        run('test').task(':test').outcome == TaskOutcome.SUCCESS
        file('build/test-results/test/TEST-testing.RootsTest.xml').text.contains('failures="0"')
        def replay = run('test')
        replay.output.contains('Configuration cache entry reused')
        replay.task(':test').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'custom test tasks use their final classes directories [modular: #modular]'() {
        given:
        javaProject()
        module('extra', '1.0', 'extra')
        append('build.gradle', '''
            sourceSets { checks }
            repositories { mavenCentral() }
            dependencies {
                checksImplementation platform('org.junit:junit-bom:5.14.3')
                checksImplementation 'org.junit.jupiter:junit-jupiter'
                checksRuntimeOnly 'org.junit.platform:junit-platform-launcher'
                checksRuntimeOnly files('repo/fixture/extra/1.0/extra-1.0.jar')
            }
            tasks.register('verify', Test) {
                useJUnitPlatform()
                testClassesDirs = sourceSets.checks.output.classesDirs
                classpath = sourceSets.checks.runtimeClasspath
            }
        ''')
        if (modular) {
            write('src/checks/java/module-info.java', '''
                open module example.checks { requires org.junit.jupiter.api; }
            ''')
        }
        write('src/checks/java/testing/RootsTest.java', """
            package testing;
            public class RootsTest {
                @org.junit.jupiter.api.Test void runtimeModuleMatchesTestMode() {
                    org.junit.jupiter.api.Assertions.assertEquals(${modular},
                        ModuleLayer.boot().findModule("extra").isPresent());
                }
            }
        """)

        expect:
        run('verify').task(':verify').outcome == TaskOutcome.SUCCESS
        def replay = run('verify')
        replay.output.contains('Configuration cache entry reused')
        replay.task(':verify').outcome == TaskOutcome.UP_TO_DATE

        where:
        modular << [false, true]
    }

    def 'unsupported module argument tasks fail only when realized'() {
        given:
        javaProject()
        append('build.gradle', '''
            tasks.withType(Copy).configureEach(java.modularity.configureArguments)
            tasks.register('unsupported', Copy)
        ''')

        expect:
        run('help').task(':help').outcome == TaskOutcome.SUCCESS

        when:
        run('unsupported')

        then:
        def failure = thrown(UnexpectedBuildFailure)
        failure.buildResult.output.contains('Unsupported module arguments task: :unsupported')
        failure.buildResult.output.contains('Expected JavaCompile, JavaExec, Test or CreateStartScripts')
    }

    def 'classpath execution does not gain module roots [inference disabled: #disabled]'() {
        given:
        javaProject()
        append('build.gradle', '''
            tasks.register('probe', JavaExec) {
                classpath = files(tasks.named('jar'))
                mainClass = 'sample.Main'
                doFirst { task -> println('ROOTS=' + task.jvmArgumentProviders.collectMany { it.asArguments().toList() }) }
            }
        ''')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main { public static void main(String[] args) { System.out.println("classpath"); } }
        ''')
        if (disabled) {
            append('build.gradle', '''
                tasks.named('probe', JavaExec) {
                    mainModule = 'com.example.library'
                    modularity.inferModulePath = false
                }
            ''')
        }

        expect:
        def result = run('probe')
        result.output.contains('classpath')
        result.output.contains('ROOTS=[]')
        run('probe').output.contains('Configuration cache entry reused')

        where:
        disabled << [false, true]
    }
}
