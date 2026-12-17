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
class ClasspathModulesSpec extends PluginFixture {
    def 'named applications and white-box tests can consume split classpath dependencies [explicit: #explicit]'() {
        given:
        javaProject()
        append('settings.gradle', "\ninclude 'first', 'second'\n")
        ['first', 'second'].each { name ->
            write("${name}/build.gradle", "plugins { id 'java-library' }")
            write("${name}/src/main/java/legacy/${name.capitalize()}.java", """
                package legacy;
                public class ${name.capitalize()} {
                    public static String value() { return "${name}"; }
                }
            """)
        }
        append('build.gradle', '''
            apply plugin: 'application'
            application { mainClass = 'sample.Main' }
            repositories { mavenCentral() }
            dependencies {
                implementation project(':first')
                implementation project(':second')
                testImplementation platform('org.junit:junit-bom:5.14.3')
                testImplementation 'org.junit.jupiter:junit-jupiter'
                testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
            }
            tasks.test { useJUnitPlatform() }
            tasks.withType(JavaCompile).configureEach(java.modularity.configureArguments)
            tasks.withType(JavaCompile).configureEach(java.modularity.configureArguments)
            tasks.register('unused', JavaExec) { throw new GradleException('unused task realized') }
        ''')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static String message() { return legacy.First.value() + legacy.Second.value(); }
                public static void main(String[] args) {
                    if (!Main.class.getModule().isNamed() || legacy.First.class.getModule().isNamed()) {
                        throw new AssertionError("Incorrect module/classpath split");
                    }
                    System.out.println(message());
                }
            }
        ''')
        write('src/test/java/sample/MainTest.java', '''
            package sample;
            class MainTest {
                @org.junit.jupiter.api.Test void classpathRemainsReadable() {
                    org.junit.jupiter.api.Assertions.assertTrue(Main.class.getModule().isNamed());
                    org.junit.jupiter.api.Assertions.assertSame(Main.class.getModule(), getClass().getModule());
                    org.junit.jupiter.api.Assertions.assertFalse(legacy.Second.class.getModule().isNamed());
                    org.junit.jupiter.api.Assertions.assertEquals("firstsecond", Main.message());
                }
            }
        ''')
        if (explicit) {
            write('src/main/java/module-info.java', '/* module misleading.name {} */ module actual.application { exports sample; }')
            append('build.gradle', "\napplication { mainModule = 'actual.application' }\n")
        }

        when:
        def result = run('run', 'test', 'installDist')

        then:
        result.output.contains('firstsecond')
        result.task(':test').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires()*.name() == ['java.base']
        def moduleName = explicit ? 'actual.application' : 'com.example.library'
        file('build/scripts/library').text.contains("--add-reads=${moduleName}=ALL-UNNAMED")
        file('build/scripts/library.bat').text.contains("--add-reads=${moduleName}=ALL-UNNAMED")
        ['first', 'second'].each { name ->
            new JarFile(file("${name}/build/libs/${name}.jar")).withCloseable { jar ->
                assert jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == null
            }
        }
        def command = new ProcessBuilder(file('build/install/library/bin/library').absolutePath).redirectErrorStream(true)
        command.environment().put('JAVA_HOME', System.getProperty('java.home'))
        def process = command.start()
        def output = process.inputStream.text
        assert process.waitFor() == 0: output
        output.contains('firstsecond')

        when:
        def replay = run('run', 'test', 'installDist')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':test').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':startScripts').outcome == TaskOutcome.UP_TO_DATE

        where:
        explicit << [false, true]
    }

    def 'compilation roots named modules before adding read grants without changing descriptor requirements'() {
        given:
        javaProject()
        append('settings.gradle', "\ninclude 'bridge', 'unused'\n")
        write('unused/build.gradle', "plugins { id 'java-library' }")
        write('unused/src/main/java/module-info.java', 'module unused {}')
        write('bridge/build.gradle', '''
            plugins { id 'java-library' }
            dependencies { api project(':unused') }
        ''')
        write('bridge/src/main/java/legacy/Bridge.java', 'package legacy; public class Bridge {}')
        write('src/main/java/sample/Library.java', 'package sample; public class Library extends legacy.Bridge {}')
        append('build.gradle', '''
            dependencies { implementation project(':bridge') }
            tasks.withType(JavaCompile).configureEach { options.compilerArgs.add('-Werror') }
            tasks.named('compileModuleInfo') {
                doFirst { task -> println('MODULE-ARGS=' + task.options.allCompilerArgs) }
            }
        ''')

        expect:
        def result = run('jar')
        result.task(':compileModuleInfo').outcome == TaskOutcome.SUCCESS
        !result.output.contains('module name in --add-reads option not found')
        result.output.contains('--add-modules=unused')
        compiledDescriptor().requires()*.name() == ['java.base']
        run('jar').output.contains('Configuration cache entry reused')
    }

    def 'service interfaces on the classpath prevent runtime module resolution'() {
        given:
        javaProject()
        append('settings.gradle', "\ninclude 'legacy'\n")
        write('legacy/build.gradle', "plugins { id 'java-library' }")
        write('legacy/src/main/java/legacy/Service.java', 'package legacy; public interface Service {}')
        write('src/main/java/sample/Provider.java', 'package sample; public class Provider implements legacy.Service {}')
        append('build.gradle', '''
            dependencies { implementation project(':legacy') }
            java.modularity.descriptor {
                uses('legacy.Service')
                provides('legacy.Service') { providers.add('sample.Provider') }
            }
        ''')

        expect:
        run('jar').task(':compileModuleInfo').outcome == TaskOutcome.NO_SOURCE
        def readiness = file('build/reports/java-module/main.txt').text
        readiness.contains('Runtime module graph analysis failed')
        readiness.contains('does not read a module that exports legacy')
        file('build/classes/java/main/sample/Provider.class').exists()
        !file('build/classes/module-info/module-info.class').exists()
        run('jar').output.contains('Configuration cache entry reused')
    }

    def 'explicit dependency modules can read the classpath too'() {
        given:
        javaProject()
        append('settings.gradle', "\ninclude 'bridge', 'legacy'\n")
        write('legacy/build.gradle', "plugins { id 'java-library' }")
        write('legacy/src/main/java/legacy/Library.java', '''
            package legacy;
            public class Library { public String value() { return "classpath readable"; } }
        ''')
        javaProject('bridge/')
        append('bridge/build.gradle', "\ndependencies { api project(':legacy') }\n")
        write('bridge/src/main/java/module-info.java', 'module bridge { exports bridge; }')
        write('bridge/src/main/java/bridge/Bridge.java', '''
            package bridge;
            public class Bridge { public static legacy.Library library() { return new legacy.Library(); } }
        ''')
        append('build.gradle', '''
            apply plugin: 'application'
            application { mainClass = 'sample.Main' }
            dependencies { implementation project(':bridge') }
        ''')
        write('src/main/java/module-info.java', 'module com.example.library { requires bridge; exports sample; }')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) {
                    if (!bridge.Bridge.class.getModule().isNamed()) { throw new AssertionError(); }
                    System.out.println(bridge.Bridge.library().value());
                }
            }
        ''')

        expect:
        run('run', 'startScripts').output.contains('classpath readable')
        file('build/scripts/library').text.contains('--add-reads=bridge=ALL-UNNAMED')
        compiledDescriptor().requires()*.name().contains('bridge')
        run('run', 'startScripts').output.contains('Configuration cache entry reused')
    }
}
