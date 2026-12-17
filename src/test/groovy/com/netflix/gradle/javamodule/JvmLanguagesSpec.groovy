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
class JvmLanguagesSpec extends PluginFixture {
    def 'compiled #language sources contribute packages and platform requirements [language applied late: #late]'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        write('build.gradle', """
            plugins {
                id 'java-library'
                id 'application'
                id 'com.netflix.nebula.java-module' apply false
                ${language == 'Kotlin' ? "id 'org.jetbrains.kotlin.jvm' version '2.4.21' apply false" : ''}
            }
            ${!late ? "apply plugin: '${plugin}'" : ''}
            apply plugin: 'com.netflix.nebula.java-module'
            ${late ? "apply plugin: '${plugin}'" : ''}
            group = 'com.example'
            version = '1.0'
            repositories { mavenCentral() }
            java.toolchain.languageVersion = JavaLanguageVersion.of(${Runtime.version().feature()})
            ${dependency ? "dependencies { implementation '${dependency}' }" : ''}
            application.mainClass = 'entry.Main'
            dependencies {
                testImplementation platform('org.junit:junit-bom:5.14.3')
                testImplementation 'org.junit.jupiter:junit-jupiter'
                testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
            }
            tasks.test { useJUnitPlatform() }
            tasks.register('unusedCompiler', JavaCompile) {
                throw new GradleException('An unrelated compiler was realized')
            }
        """)
        write('src/main/java/support/JavaSupport.java', '''
            package support;
            public class JavaSupport { public static String value() { return "support"; } }
        ''')
        write('src/main/java/entry/Main.java', '''
            package entry;
            public class Main {
                public static void main(String[] args) throws Exception {
                    Class<?> library = Class.forName("sample.Library");
                    System.out.println(library.getMethod("value").invoke(library.getConstructor().newInstance()));
                    System.out.println("module=" + library.getModule().getName());
                }
            }
        ''')
        write("src/main/${sourceDirectory}/sample/Library.${extension}", source)
        write('src/test/java/sample/LibraryTest.java', '''
            package sample;
            class LibraryTest {
                @org.junit.jupiter.api.Test void moduleContainsLanguageClasses() {
                    org.junit.jupiter.api.Assertions.assertEquals("com.example.library", Library.class.getModule().getName());
                    org.junit.jupiter.api.Assertions.assertSame(Library.class.getModule(), getClass().getModule());
                    org.junit.jupiter.api.Assertions.assertEquals("java.sql.DriverManagersupport", new Library().value());
                }
            }
        ''')

        when:
        def result = run('classes', 'jar', ':run', 'test')
        def descriptor = compiledDescriptor()

        then:
        result.tasks*.path.indexOf(compiler) < result.tasks*.path.indexOf(':generateModuleInfo')
        descriptor.exports()*.source().toSet() == ['entry', 'support', 'sample'].toSet()
        descriptor.requires()*.name().contains('java.sql')
        result.output.contains('java.sql.DriverManagersupport')
        result.output.contains('module=com.example.library')
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getEntry('module-info.class') != null && jar.getEntry('sample/Library.class') != null
        }

        when:
        def replay = run('classes', 'jar', ':run', 'test')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':compileModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':test').outcome == TaskOutcome.UP_TO_DATE
        replay.output.contains('module=com.example.library')

        where:
        [language, plugin, dependency, sourceDirectory, extension, compiler, source, late] << languages().collectMany { entry ->
            [entry + [false], entry + [true]]
        }
    }

    def 'language plugins activate modules without explicit Java plugins for #language [language applied late: #late]'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        write('build.gradle', """
            plugins {
                id 'com.netflix.nebula.java-module' apply false
                ${language == 'Kotlin' ? "id 'org.jetbrains.kotlin.jvm' version '2.4.21' apply false" : ''}
            }
            ${!late ? "apply plugin: '${plugin}'" : ''}
            apply plugin: 'com.netflix.nebula.java-module'
            ${late ? "apply plugin: '${plugin}'" : ''}
            assert plugins.hasPlugin('java')
            assert !plugins.hasPlugin('java-library')
            assert !plugins.hasPlugin('application')
            group = 'com.example'
            version = '1.0'
            repositories { mavenCentral() }
            java.toolchain.languageVersion = JavaLanguageVersion.of(${Runtime.version().feature()})
            ${dependency ? "dependencies { implementation '${dependency}' }" : ''}
            dependencies {
                testImplementation platform('org.junit:junit-bom:5.14.3')
                testImplementation 'org.junit.jupiter:junit-jupiter'
                testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
            }
            tasks.test { useJUnitPlatform() }
            tasks.register('unusedCompiler', JavaCompile) {
                throw new GradleException('An unrelated compiler was realized')
            }
        """)
        write("src/main/${sourceDirectory}/sample/Library.${extension}", source.replace(' + support.JavaSupport.value()', ''))
        write('src/test/java/sample/LibraryTest.java', '''
            package sample;
            class LibraryTest {
                @org.junit.jupiter.api.Test void moduleContainsLanguageClasses() {
                    org.junit.jupiter.api.Assertions.assertEquals("com.example.library", Library.class.getModule().getName());
                    org.junit.jupiter.api.Assertions.assertSame(Library.class.getModule(), getClass().getModule());
                    org.junit.jupiter.api.Assertions.assertEquals("java.sql.DriverManager", new Library().value());
                }
            }
        ''')

        when:
        def result = run('classes', 'jar', 'test')
        def descriptor = compiledDescriptor()

        then:
        result.task(':compileJava').outcome == TaskOutcome.NO_SOURCE
        result.tasks*.path.indexOf(compiler) < result.tasks*.path.indexOf(':generateModuleInfo')
        descriptor.exports()*.source().toSet() == ['sample'].toSet()
        descriptor.requires()*.name().contains('java.sql')
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getEntry('module-info.class') != null && jar.getEntry('sample/Library.class') != null
        }

        when:
        def replay = run('classes', 'jar', 'test')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':compileModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':test').outcome == TaskOutcome.UP_TO_DATE

        where:
        [language, plugin, dependency, sourceDirectory, extension, compiler, source, late] << languages().collectMany { entry ->
            [entry + [false], entry + [true]]
        }
    }

    private static List<List> languages() {
        [
            ['Groovy', 'groovy', 'org.apache.groovy:groovy:4.0.32', 'groovy', 'groovy', ':compileGroovy', '''
                package sample
                class Library {
                    String value() { java.sql.DriverManager.class.name + support.JavaSupport.value() }
                }
            '''],
            ['Scala 2', 'scala', 'org.scala-lang:scala-library:2.13.18', 'scala', 'scala', ':compileScala', '''
                package sample
                class Library {
                    def value(): String = classOf[java.sql.DriverManager].getName + support.JavaSupport.value()
                }
            '''],
            ['Scala 3', 'scala', 'org.scala-lang:scala3-library_3:3.9.0', 'scala', 'scala', ':compileScala', '''
                package sample
                class Library {
                    def value(): String = classOf[java.sql.DriverManager].getName + support.JavaSupport.value()
                }
            '''],
            ['Kotlin', 'org.jetbrains.kotlin.jvm', '', 'kotlin', 'kt', ':compileKotlin', '''
                package sample
                class Library {
                    fun value(): String = java.sql.DriverManager::class.java.name + support.JavaSupport.value()
                }
            ''']
        ]
    }
}
