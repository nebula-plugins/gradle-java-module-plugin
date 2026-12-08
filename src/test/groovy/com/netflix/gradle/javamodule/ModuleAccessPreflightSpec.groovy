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

import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

@NullMarked
class ModuleAccessPreflightSpec extends PluginFixture {
    def 'compiler grants hold back adoption and clear stale descriptors [split: #split]'() {
        given:
        library()
        append('build.gradle', """
            java.toolchain.languageVersion = JavaLanguageVersion.of(21)
            tasks.named('generateModuleInfo').get()
            def recipient = providers.gradleProperty('recipient').getOrElse('ALL-UNNAMED')
            tasks.named('compileJava', JavaCompile) {
                def operand = 'java.base/jdk.internal.misc=' + recipient
                options.compilerArgs.addAll(${split} ? ['--add-exports', operand] : ['--add-exports=' + operand])
            }
        """)
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library {
                public static Object unsafe() { return jdk.internal.misc.Unsafe.getUnsafe(); }
            }
        ''')
        run(':jar', '-Precipient=com.example.library')
        assert file('build/classes/java/main/module-info.class').isFile()

        when:
        def blocked = run(':jar')

        then:
        blocked.task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().startsWith('unready\n')
        report().contains('compileJava')
        report().contains('--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED')
        file('build/module-info/main/module-info.java').isFile()
        file('build/classes/java/main/sample/api/Library.class').isFile()
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/module-info/main/classes/module-info.class').exists()
        !file('build/classes/java/main/module-info.class').exists()
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar -> jar.getEntry('module-info.class') == null }

        when:
        def replay = run(':jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE

        when:
        run(':jar', '-Precipient=com.example.library')

        then:
        report() == 'ready\ncom.example.library\n'
        file('build/classes/java/main/module-info.class').withDataInputStream {
            it.readInt()
            it.readUnsignedShort()
            it.readUnsignedShort() == 65
        }

        where:
        split << [false, true]
    }

    def 'main access declarations are checked without building their metadata: #declaration'() {
        given:
        library()
        append('build.gradle', """
            apply plugin: 'com.netflix.nebula.java-access'
            sourceSets.main.javaAccess { ${declaration} }
            tasks.named('generateModuleInfo') { inferProvides = false }
        """)

        when:
        def result = run(':generateModuleInfo')

        then:
        result.tasks*.path == [':generateModuleInfo']
        report().startsWith('unready\n')
        report().contains('sourceSets.main.javaAccess')
        report().contains(argument)
        file('build/module-info/main/module-info.java').isFile()
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/java/main').exists()
        !file('build/resources/main').exists()

        when:
        def replay = run(':generateModuleInfo')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE

        where:
        declaration                                                        | argument
        "exports('java.base', 'jdk.internal.misc', 'ALL-UNNAMED')"           | '--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED'
        "opens('java.base', 'java.lang', 'ALL-UNNAMED')"                     | '--add-opens=java.base/java.lang=ALL-UNNAMED'
        "nativeAccess('ALL-UNNAMED')"                                       | '--enable-native-access=ALL-UNNAMED'
        "finalFieldMutation('ALL-UNNAMED')"                                 | '--enable-final-field-mutation=ALL-UNNAMED'
    }

    def 'compiler argument providers are checked including multiple recipients'() {
        given:
        library()
        append('build.gradle', '''
            class AccessArguments implements CommandLineArgumentProvider {
                @Input List<String> arguments = [
                    '--add-exports', 'java.base/jdk.internal.misc=example.other,ALL-UNNAMED'
                ]
                Iterable<String> asArguments() { arguments }
            }
            tasks.named('compileJava', JavaCompile) {
                options.compilerArgumentProviders.add(new AccessArguments())
            }
        ''')

        when:
        run(':generateModuleInfo')

        then:
        report().contains('--add-exports=java.base/jdk.internal.misc=example.other,ALL-UNNAMED')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
    }

    def 'compiler arguments and argument providers form one argument sequence'() {
        given:
        library()
        append('build.gradle', '''
            class AccessOperand implements CommandLineArgumentProvider {
                @Input String operand = 'java.base/jdk.internal.misc=ALL-UNNAMED'
                Iterable<String> asArguments() { [operand] }
            }
            tasks.named('compileJava', JavaCompile) {
                options.compilerArgs.add('--add-exports')
                options.compilerArgumentProviders.add(new AccessOperand())
            }
        ''')

        when:
        def result = run(':jar')

        then:
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().startsWith('unready\n')
        report().contains('--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED')
    }

    def 'compiler grants propagated through local jars are checked after their metadata is built'() {
        given:
        library()
        append('build.gradle', '''
            apply plugin: 'com.netflix.nebula.java-access'
            sourceSets.create('helper')
            sourceSets.helper.javaAccess.exports('java.base', 'jdk.internal.misc', 'ALL-UNNAMED')
            def helperJar = tasks.register('helperJar', Jar) {
                archiveClassifier = 'helper'
                from sourceSets.helper.output
            }
            dependencies { implementation files(helperJar) }
        ''')
        write('src/helper/java/module-info.java', 'module fixture.helper {}')
        write('src/helper/java/helper/Type.java', 'package helper; public class Type {}')

        when:
        def result = run(':generateModuleInfo')

        then:
        result.task(':helperJar').outcome == TaskOutcome.SUCCESS
        result.task(':compileJava') == null
        report().startsWith('unready\n')
        report().contains('--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/java/main').exists()

        when:
        def replay = run(':generateModuleInfo')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'application defaults are checked only for the candidate module [candidate: #candidate]'() {
        given:
        library()
        append('build.gradle', """
            apply plugin: 'application'
            tasks.named('generateModuleInfo').get()
            application {
                mainClass = 'sample.api.Library'
                ${candidate ? '' : "mainModule = 'other.application'"}
                applicationDefaultJvmArgs = ['--add-opens', 'java.base/java.lang=ALL-UNNAMED']
            }
        """)

        when:
        run(':generateModuleInfo')

        then:
        report().startsWith(candidate ? 'unready\n' : 'ready\n')
        report().contains('application.applicationDefaultJvmArgs') == candidate
        file('build/generated/sources/module-info/main/module-info.java').exists() == !candidate

        where:
        candidate << [false, true]
    }

    def 'test declarations and unrealized tasks do not leak into main readiness'() {
        given:
        library()
        append('build.gradle', '''
            apply plugin: 'com.netflix.nebula.java-access'
            sourceSets.test.javaAccess.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            tasks.named('generateModuleInfo') { inferProvides = false }
            sourceSets.create('unrelated')
            sourceSets.unrelated.javaAccess.nativeAccess('ALL-UNNAMED')
            tasks.register('unusedExec', JavaExec) {
                throw new GradleException('unused execution was realized')
            }
            tasks.register('unusedTest', Test) {
                throw new GradleException('unused tests were realized')
            }
        ''')

        when:
        def result = run(':generateModuleInfo')

        then:
        result.tasks*.path == [':generateModuleInfo']
        report().startsWith('ready\n')
    }

    def 'unrelated argument values are not mistaken for unnamed module grants'() {
        given:
        library()
        append('build.gradle', '''
            tasks.named('compileJava', JavaCompile) {
                options.compilerArgs.addAll([
                    '-Avalue=ALL-UNNAMED',
                    '--add-exports=java.base/jdk.internal.misc=example.ALLUNNAMED'
                ])
            }
        ''')

        expect:
        run(':generateModuleInfo').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().startsWith('ready\n')
    }

    def 'runtime requirements in dependencies do not gate descriptor generation'() {
        given:
        library()
        def dependency = module('dependency', '1.0', 'fixture.dependency')
        def manifest = new JarFile(dependency).withCloseable { it.manifest }
        new JarOutputStream(new FileOutputStream(dependency), manifest).withCloseable { jar ->
            jar.putNextEntry(new JarEntry('META-INF/com.netflix.module.ModuleRuntimeAccess.properties'))
            jar.write('add-opens=java.base/java.lang=fixture.dependency\n'.bytes)
            jar.closeEntry()
        }
        append('build.gradle', "dependencies { implementation files('repo/fixture/dependency/1.0/dependency-1.0.jar') }\n")

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().startsWith('ready\n')
        compiledDescriptor().requires()*.name().contains('fixture.dependency')
    }

    def 'a checked in descriptor is not subject to the adoption gate'() {
        given:
        library()
        write('src/main/java/module-info.java', 'module com.example.library { exports sample.api; }')
        append('build.gradle', '''
            tasks.named('compileJava', JavaCompile) {
                options.compilerArgs.add('--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED')
            }
        ''')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        !file('build/reports/java-module/main.txt').exists()
        compiledDescriptor().name() == 'com.example.library'
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }

    private String report() {
        file('build/reports/java-module/main.txt').text
    }
}
