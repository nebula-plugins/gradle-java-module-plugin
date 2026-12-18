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
class CompiledModuleSpec extends PluginFixture {
    def 'classes produces a separate descriptor after ordinary compilation'() {
        given:
        javaProject()
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library {
                public String value() { return java.sql.DriverManager.class.getName(); }
            }
        ''')
        append('build.gradle', '''
            tasks.register('unusedCompiler', JavaCompile) {
                throw new GradleException('An unrelated compiler was realized')
            }
        ''')

        when:
        def result = run('classes', 'jar', '--build-cache')
        def order = result.tasks*.path

        then:
        order.indexOf(':compileJava') < order.indexOf(':generateModuleInfo')
        order.indexOf(':generateModuleInfo') < order.indexOf(':compileModuleInfo')
        !file('build/classes/java/main/module-info.class').exists()
        generatedDescriptor().requires()*.name().contains('java.sql')
        !file('build/generated/sources/module-info/main/module-info.java').text.contains('requires java.base;')
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getEntry('module-info.class') != null && jar.getEntry('sample/Library.class') != null
        }

        when:
        def replay = run('classes', 'jar', '--build-cache')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':compileModuleInfo').outcome == TaskOutcome.UP_TO_DATE

        when:
        def restored = run('clean', 'classes', 'jar', '--build-cache')

        then:
        restored.task(':compileJava').outcome == TaskOutcome.FROM_CACHE
        restored.task(':generateModuleInfo').outcome == TaskOutcome.FROM_CACHE
        restored.task(':compileModuleInfo').outcome == TaskOutcome.FROM_CACHE
        generatedDescriptor().requires()*.name().contains('java.sql')
    }

    def 'a source-less module exposes API dependencies to downstream modules'() {
        given:
        javaProject()
        append('settings.gradle', "\ninclude 'dependency', 'consumer'\n")
        append('build.gradle', "\ndependencies { api project(':dependency') }\n")
        write('dependency/build.gradle', "plugins { id 'java-library' }")
        write('dependency/src/main/java/module-info.java', '''
            module fixture.dependency { exports dependency; }
        ''')
        write('dependency/src/main/java/dependency/Library.java', '''
            package dependency;
            public class Library {
                public static String value() { return "dependency exposed"; }
            }
        ''')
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
                public static void main(String[] args) {
                    System.out.println(dependency.Library.value());
                }
            }
        ''')

        when:
        def result = run(':jar', ':consumer:run')
        def descriptor = generatedDescriptor()

        then:
        result.task(':compileJava').outcome == TaskOutcome.NO_SOURCE
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        result.task(':compileModuleInfo').outcome == TaskOutcome.SUCCESS
        descriptor.name() == 'com.example.library'
        descriptor.packages().empty
        descriptor.exports().empty
        descriptor.requires().find { it.name() == 'fixture.dependency' }.modifiers()*.name() == ['TRANSITIVE']
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getInputStream(jar.getEntry('module-info.class')).withCloseable {
                ModuleDescriptor.read(it) == descriptor
            }
        }
        result.output.contains('dependency exposed')

        when:
        def replay = run(':jar', ':consumer:run')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':compileJava').outcome == TaskOutcome.NO_SOURCE
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':compileModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.output.contains('dependency exposed')
    }

    def 'bytecode changes update platform requirements without affecting source compilation'() {
        given:
        javaProject()
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library { public Object value() { return java.sql.DriverManager.class; } }
        ''')
        run('jar')
        assert generatedDescriptor().requires()*.name().contains('java.sql')

        when:
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library { public Object value() { return javax.xml.parsers.DocumentBuilderFactory.class; } }
        ''')
        def changed = run('jar')

        then:
        changed.output.contains('Configuration cache entry reused')
        changed.task(':compileJava').outcome == TaskOutcome.SUCCESS
        generatedDescriptor().requires()*.name().contains('java.xml')
        !generatedDescriptor().requires()*.name().contains('java.sql')
        !file('build/classes/java/main/module-info.class').exists()
    }

    def 'explicit system requirements customize inferred requirements'() {
        given:
        javaProject()
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library { public Object value() { return java.util.logging.Logger.getGlobal(); } }
        ''')
        append('build.gradle', '''
            java.modularity.descriptor.requires('java.logging') { transitive = true }
        ''')

        when:
        run('jar')

        then:
        generatedDescriptor().requires().find { it.name() == 'java.logging' }.modifiers()*.name() == ['TRANSITIVE']
    }

    def 'class contributors registered after generation retain their producer dependencies'() {
        given:
        javaProject()
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        write('additional/extra/Additional.java', '''
            package extra;
            public class Additional { public Object value() { return java.sql.DriverManager.class; } }
        ''')
        append('build.gradle', '''
            def additional = tasks.register('compileAdditional', JavaCompile) {
                source('additional')
                classpath = files()
                destinationDirectory = layout.buildDirectory.dir('classes/additional')
            }
            sourceSets.main.output.classesDirs.from(additional.flatMap { it.destinationDirectory })
        ''')

        when:
        def result = run('classes', 'jar')

        then:
        result.tasks*.path.indexOf(':compileAdditional') < result.tasks*.path.indexOf(':generateModuleInfo')
        generatedDescriptor().exports()*.source().toSet() == ['sample', 'extra'].toSet()
        generatedDescriptor().requires()*.name().contains('java.sql')
        run('classes', 'jar').output.contains('Configuration cache entry reused')
    }

    def 'explicit dependency descriptors carry their own platform requirements'() {
        given:
        javaProject()
        append('settings.gradle', "\ninclude 'dependency'\n")
        write('dependency/build.gradle', "plugins { id 'java-library' }")
        write('dependency/src/main/java/module-info.java', '''
            module fixture.dependency {
                requires java.sql;
                exports dependency;
            }
        ''')
        write('dependency/src/main/java/dependency/Library.java', '''
            package dependency;
            public class Library {
                public static String value() { return java.sql.DriverManager.class.getName(); }
            }
        ''')
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library { public String value() { return dependency.Library.value(); } }
        ''')
        append('build.gradle', "\ndependencies { implementation project(':dependency') }\n")

        when:
        run('jar')

        then:
        generatedDescriptor().requires()*.name().contains('fixture.dependency')
        !generatedDescriptor().requires()*.name().contains('java.sql')
        !file('build/reports/java-module/main.txt').text.contains('unready')
    }

    def 'service provider files written to compiler outputs participate in generation'() {
        given:
        javaProject()
        write('src/main/java/sample/Service.java', 'package sample; public interface Service {}')
        write('src/main/java/sample/Provider.java', 'package sample; public class Provider implements Service {}')
        append('build.gradle', '''
            tasks.named('compileJava') {
                doLast { task ->
                    def services = task.destinationDirectory.file('META-INF/services/sample.Service').get().asFile
                    services.parentFile.mkdirs()
                    services.text = 'sample.Provider'
                }
            }
        ''')

        when:
        run('jar')

        then:
        generatedDescriptor().provides().first().service() == 'sample.Service'
        generatedDescriptor().provides().first().providers() == ['sample.Provider']
        run('jar').output.contains('Configuration cache entry reused')
    }

    def 'platform analysis uses the compilation toolchain and descriptor release'() {
        given:
        javaProject()
        append('build.gradle', '''
            java.toolchain.languageVersion = JavaLanguageVersion.of(11)
            tasks.compileJava.options.release = 9
        ''')
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library { public Object value() { return java.sql.DriverManager.class; } }
        ''')

        when:
        run('jar')

        then:
        generatedDescriptor().requires()*.name().contains('java.sql')
        file('build/classes/module-info/module-info.class').withDataInputStream {
            it.readInt()
            it.readUnsignedShort()
            it.readUnsignedShort() == 53
        }
    }

    private ModuleDescriptor generatedDescriptor() {
        file('build/classes/module-info/module-info.class').withInputStream { ModuleDescriptor.read(it) }
    }
}
