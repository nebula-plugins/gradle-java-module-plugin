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
class WhiteboxTestSpec extends PluginFixture {
    def 'tests run in the production module with their own classes and resources [explicit: #explicit]'() {
        given:
        projectWithTests()
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library {
                static String message() { return "package access"; }
                public static java.io.InputStream resource() { return Library.class.getResourceAsStream("main.txt"); }
            }
        ''')
        write('src/main/resources/sample/main.txt', 'main resource')
        write('src/main/resources/sample/override.txt', 'main')
        write('src/test/resources/sample/override.txt', 'test')
        write('src/test/resources/sample/test.txt', 'test resource')
        if (explicit) {
            write('src/main/java/module-info.java', 'module custom.library { exports sample; }')
        } else {
            append('build.gradle', '\njava.modularity.descriptor.open = false\n')
        }
        String name = explicit ? 'custom.library' : 'com.example.library'
        write('src/test/java/sample/LibraryTest.java', """
            package sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class LibraryTest {
                @Test void whitebox() throws Exception {
                    assertEquals("package access", Library.message());
                    assertEquals("${name}", Library.class.getModule().getName());
                    assertSame(Library.class.getModule(), getClass().getModule());
                    assertFalse(Test.class.getModule().isNamed());
                    assertTrue(Library.class.getModule().canRead(Test.class.getModule()));
                    assertEquals("main resource", new String(Library.resource().readAllBytes()));
                    assertEquals("test resource", new String(getClass().getResourceAsStream("test.txt").readAllBytes()));
                    assertEquals("test", new String(Library.class.getResourceAsStream("override.txt").readAllBytes()));
                    assertNotNull(java.sql.Driver.class);
                }
            }
        """)

        when:
        def result = run('test', 'jar')

        then:
        result.task(':generateTestModuleInfo').outcome == TaskOutcome.SUCCESS
        result.task(':compileTestModuleInfo').outcome == TaskOutcome.SUCCESS
        result.task(':testModuleJar').outcome == TaskOutcome.SUCCESS
        result.task(':test').outcome == TaskOutcome.SUCCESS
        def testDescriptor = descriptor('build/classes/test-module-info/module-info.class')
        testDescriptor.name() == name
        testDescriptor.open
        testDescriptor.requires()*.name().contains('java.sql')
        !compiledDescriptor().requires()*.name().contains('java.sql')
        !compiledDescriptor().open
        !file('build/resources/test/module-info.class').exists()
        !file('build/classes/java/test/module-info.class').exists()
        def published = new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            assert jar.getJarEntry('sample/LibraryTest.class') == null
            ModuleDescriptor.read(jar.getInputStream(jar.getJarEntry('module-info.class')))
        }
        !published.open

        when:
        def replay = run('test', 'jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':test').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':testModuleJar').outcome == TaskOutcome.UP_TO_DATE

        where:
        explicit << [false, true]
    }

    def 'additional JVM test suites use the same source set wiring [project dependency: #projectDependency]'() {
        given:
        projectWithTests()
        write('src/main/java/sample/Library.java', 'package sample; public class Library { static String message() { return "main"; } }')
        append('build.gradle', '''
            sourceSets { unused }
            tasks.named('compileUnusedJava') { throw new GradleException('unused compiler realized') }
            tasks.register('unusedTest', Test) { throw new GradleException('unused test realized') }
            testing.suites.register('integration', JvmTestSuite) {
                useJUnitJupiter('5.14.3')
            }
        ''')
        if (projectDependency) {
            append('build.gradle', '''
                testing.suites.named('integration') {
                    dependencies { implementation(project()) }
                }
                tasks.named('compileIntegrationJava',
                    java.modularity.automaticModuleNames.configureTask(configurations.integrationCompileClasspath))
            ''')
        } else {
            append('build.gradle', '''
                sourceSets.integration.compileClasspath += files(providers.provider { sourceSets.main.output })
                sourceSets.integration.runtimeClasspath += files(providers.provider { sourceSets.main.output })
                sourceSets.main.java.destinationDirectory = layout.projectDirectory.dir('custom-classes')
            ''')
        }
        write('src/integration/java/sample/IntegrationTest.java', '''
            package sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class IntegrationTest {
                @Test void whitebox() {
                    assertEquals("main", Library.message());
                    assertEquals("com.example.library", getClass().getModule().getName());
                    assertSame(Library.class.getModule(), getClass().getModule());
                }
            }
        ''')

        expect:
        run('integration').task(':integration').outcome == TaskOutcome.SUCCESS
        def replay = run('integration')
        replay.output.contains('Configuration cache entry reused')
        replay.task(':integration').outcome == TaskOutcome.UP_TO_DATE

        where:
        projectDependency << [false, true]
    }

    def 'test-only dependencies remain on the classpath even when they have split packages'() {
        given:
        projectWithTests()
        append('settings.gradle', "\ninclude 'one', 'two'\n")
        ['one', 'two'].each { name ->
            write("${name}/build.gradle", """
                plugins { id 'java-library' }
                tasks.named('jar') { manifest.attributes('Automatic-Module-Name': '${name}') }
            """)
            write("${name}/src/main/java/shared/${name.capitalize()}.java", "package shared; public class ${name.capitalize()} {}")
        }
        append('build.gradle', "dependencies { testImplementation project(':one'); testImplementation project(':two') }")
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        write('src/test/java/sample/LibraryTest.java', '''
            package sample;
            class LibraryTest {
                @org.junit.jupiter.api.Test void classpathLibraries() {
                    org.junit.jupiter.api.Assertions.assertEquals("com.example.library", Library.class.getModule().getName());
                    org.junit.jupiter.api.Assertions.assertFalse(shared.One.class.getModule().isNamed());
                    org.junit.jupiter.api.Assertions.assertFalse(shared.Two.class.getModule().isNamed());
                }
            }
        ''')

        expect:
        run('test').task(':test').outcome == TaskOutcome.SUCCESS
        run('test').output.contains('Configuration cache entry reused')
    }

    def 'tests remain on the classpath when the production descriptor is unavailable'() {
        given:
        projectWithTests()
        append('build.gradle', 'tasks.named("compileJava", JavaCompile) { options.release = 8 }')
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        write('src/test/java/sample/LibraryTest.java', '''
            package sample;
            class LibraryTest {
                @org.junit.jupiter.api.Test void classpathFallback() {
                    org.junit.jupiter.api.Assertions.assertFalse(Library.class.getModule().isNamed());
                    org.junit.jupiter.api.Assertions.assertSame(Library.class.getModule(), getClass().getModule());
                }
            }
        ''')

        expect:
        run('test').task(':test').outcome == TaskOutcome.SUCCESS
        !file('build/classes/test-module-info/module-info.class').exists()
        run('test').output.contains('Configuration cache entry reused')
    }

    def 'white-box compilation and runtime retain main and test access grants'() {
        given:
        projectWithTests()
        write('src/main/java/module-info.java', 'module custom.library { exports sample; }')
        append('build.gradle', '''
            sourceSets.main.javaAccess {
                exports('java.base', 'jdk.internal.misc', 'custom.library')
                opens('java.base', 'java.lang', 'custom.library')
            }
            sourceSets.test.javaAccess.opens('java.base', 'java.util', 'custom.library')
        ''')
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library { public static Object unsafe() { return jdk.internal.misc.Unsafe.getUnsafe(); } }
        ''')
        write('src/test/java/sample/LibraryTest.java', '''
            package sample;
            class LibraryTest {
                @org.junit.jupiter.api.Test void access() throws Exception {
                    org.junit.jupiter.api.Assertions.assertSame(jdk.internal.misc.Unsafe.getUnsafe(), Library.unsafe());
                    String.class.getDeclaredField("value").setAccessible(true);
                    java.util.ArrayList.class.getDeclaredField("elementData").setAccessible(true);
                    org.junit.jupiter.api.Assertions.assertEquals("custom.library", getClass().getModule().getName());
                }
            }
        ''')

        expect:
        run('test').task(':test').outcome == TaskOutcome.SUCCESS
        run('test').output.contains('Configuration cache entry reused')
    }

    def 'an independent suite does not inherit main from dependency configuration inheritance'() {
        given:
        projectWithTests()
        append('build.gradle', '''
            tasks.named('compileJava') { throw new GradleException('main compiler realized') }
            testing.suites.register('independent', JvmTestSuite) { useJUnitJupiter('5.14.3') }
            configurations.independentImplementation.extendsFrom(configurations.implementation)
        ''')
        write('src/independent/java/testing/IndependentTest.java', '''
            package testing;
            class IndependentTest {
                @org.junit.jupiter.api.Test void classpath() {
                    org.junit.jupiter.api.Assertions.assertFalse(getClass().getModule().isNamed());
                }
            }
        ''')

        expect:
        run('independent').task(':independent').outcome == TaskOutcome.SUCCESS
        run('independent').output.contains('Configuration cache entry reused')
    }

    def 'disabling test module inference leaves the normal test execution unchanged'() {
        given:
        projectWithTests()
        append('build.gradle', 'tasks.test { modularity.inferModulePath = false }')
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        write('src/test/java/sample/LibraryTest.java', '''
            package sample;
            class LibraryTest {
                @org.junit.jupiter.api.Test void classpath() {
                    org.junit.jupiter.api.Assertions.assertFalse(Library.class.getModule().isNamed());
                }
            }
        ''')

        when:
        def result = run('test')

        then:
        result.task(':test').outcome == TaskOutcome.SUCCESS
        result.task(':generateTestModuleInfo') == null
        run('test').output.contains('Configuration cache entry reused')
    }

    def 'the test descriptor combines production and test service providers'() {
        given:
        projectWithTests()
        append('build.gradle', "java.modularity.descriptor.uses('sample.Service')")
        write('src/main/java/sample/Service.java', 'package sample; public interface Service {}')
        write('src/main/java/sample/MainService.java', 'package sample; public class MainService implements Service {}')
        write('src/main/resources/META-INF/services/sample.Service', 'sample.MainService')
        write('src/test/java/testing/TestService.java', 'package testing; public class TestService implements sample.Service {}')
        write('src/test/resources/META-INF/services/sample.Service', 'testing.TestService')
        write('src/test/java/testing/ServicesTest.java', '''
            package testing;
            class ServicesTest {
                @org.junit.jupiter.api.Test void providers() {
                    var types = java.util.ServiceLoader.load(sample.Service.class).stream()
                        .map(provider -> provider.type().getName()).sorted().toList();
                    org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("sample.MainService", "testing.TestService"), types);
                    org.junit.jupiter.api.Assertions.assertEquals("com.example.library", getClass().getModule().getName());
                }
            }
        ''')

        expect:
        run('test').task(':test').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().provides().find { it.service() == 'sample.Service' }.providers() == ['sample.MainService']
        run('test').output.contains('Configuration cache entry reused')
    }

    def 'removing the production descriptor also removes the test descriptor'() {
        given:
        projectWithTests()
        append('build.gradle', 'tasks.test { systemProperty "expectedModule", "com.example.library" }')
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        write('src/test/java/sample/LibraryTest.java', '''
            package sample;
            class LibraryTest {
                @org.junit.jupiter.api.Test void mode() {
                    var expected = System.getProperty("expectedModule");
                    org.junit.jupiter.api.Assertions.assertEquals(expected.isEmpty() ? null : expected, Library.class.getModule().getName());
                    org.junit.jupiter.api.Assertions.assertSame(Library.class.getModule(), getClass().getModule());
                }
            }
        ''')
        run('test')
        assert file('build/classes/test-module-info/module-info.class').isFile()

        when:
        append('build.gradle', '''
            tasks.named('compileJava', JavaCompile) { options.release = 8 }
            tasks.test { systemProperty 'expectedModule', '' }
        ''')
        def result = run('test')

        then:
        result.task(':test').outcome == TaskOutcome.SUCCESS
        !file('build/classes/test-module-info/module-info.class').exists()
        new JarFile(file('build/libs/library-1.0-test-module.jar')).withCloseable { jar -> jar.getJarEntry('module-info.class') == null }
        run('test').output.contains('Configuration cache entry reused')
    }

    def 'test module JAR copy sources include production classes before execution [project dependency: #projectDependency]'() {
        given:
        projectWithTests()
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        if (projectDependency) {
            append('build.gradle', "dependencies { testImplementation project() }")
        }
        append('build.gradle', '''
            tasks.named('testModuleJar') {
                doFirst { task ->
                    assert task.source.files.any { it.name == 'Library.class' } : 'Production classes are missing from the configured copy sources'
                }
            }
        ''')

        expect:
        run('testModuleJar').task(':testModuleJar').outcome == TaskOutcome.SUCCESS
        def replay = run('testModuleJar')
        replay.output.contains('Configuration cache entry reused')
        replay.task(':testModuleJar').outcome == TaskOutcome.UP_TO_DATE

        where:
        projectDependency << [false, true]
    }

    private void projectWithTests() {
        javaProject()
        append('build.gradle', '''
            repositories { mavenCentral() }
            dependencies {
                testImplementation platform('org.junit:junit-bom:5.14.3')
                testImplementation 'org.junit.jupiter:junit-jupiter'
                testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
            }
            tasks.test { useJUnitPlatform() }
        ''')
    }

    private ModuleDescriptor descriptor(String path) {
        file(path).withInputStream { ModuleDescriptor.read(it) }
    }
}
