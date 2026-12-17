/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jspecify.annotations.NullMarked

@NullMarked
class JavaAccessConventionSpec extends PluginFixture {
    def 'compilation follows source set ownership and consumed outputs'() {
        given:
        application()
        append('build.gradle', '''
            sourceSets.create('isolated')
            tasks.named('compileJava').get()
            tasks.named('compileTestJava').get()
            sourceSets.main.javaAccess.exports('java.base', 'jdk.internal.misc', 'ALL-UNNAMED')
            sourceSets.test.javaAccess.exports('java.base', 'jdk.internal.vm.annotation', 'ALL-UNNAMED')
            tasks.withType(JavaCompile).configureEach {
                doFirst { task -> println('ACCESS ' + task.name + '=' + task.options.allCompilerArgs) }
            }
        ''')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main { public static Object unsafe() { return jdk.internal.misc.Unsafe.getUnsafe(); } }
        ''')
        write('src/test/java/sample/CompilationTest.java', '''
            package sample;
            public class CompilationTest {
                @jdk.internal.vm.annotation.Stable Object unsafe = jdk.internal.misc.Unsafe.getUnsafe();
            }
        ''')
        write('src/isolated/java/isolated/Plain.java', 'package isolated; public class Plain {}')

        when:
        def result = run(':compileTestJava', ':compileIsolatedJava')

        then:
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        result.task(':compileTestJava').outcome == TaskOutcome.SUCCESS
        result.output.contains('ACCESS compileJava=[--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED]')
        result.output.contains('ACCESS compileTestJava=[--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED, --add-exports=java.base/jdk.internal.vm.annotation=ALL-UNNAMED]')
        result.output.contains('ACCESS compileIsolatedJava=[]')

        when:
        def replay = run(':compileTestJava', ':compileIsolatedJava')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':compileTestJava').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'test execution combines main and test grants without duplicates'() {
        given:
        application()
        append('build.gradle', '''
            repositories { mavenCentral() }
            dependencies {
                testImplementation platform('org.junit:junit-bom:5.14.3')
                testImplementation 'org.junit.jupiter:junit-jupiter'
                testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
            }
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            sourceSets.test.javaAccess {
                opens('java.base', 'java.lang', 'ALL-UNNAMED')
                opens('java.base', 'java.util', 'ALL-UNNAMED')
            }
            tasks.test {
                useJUnitPlatform()
                doFirst { task -> println('ACCESS test=' + task.jvmArgumentProviders.collectMany { it.asArguments().toList() }) }
            }
        ''')
        write('src/test/java/sample/AccessTest.java', '''
            package sample;
            import org.junit.jupiter.api.Test;
            public class AccessTest {
                @Test void opensAreAvailable() throws Exception {
                    String.class.getDeclaredField("value").setAccessible(true);
                    java.util.ArrayList.class.getDeclaredField("elementData").setAccessible(true);
                }
            }
        ''')

        when:
        def result = run(':test')

        then:
        result.task(':test').outcome == TaskOutcome.SUCCESS
        result.output.contains('ACCESS test=[--add-opens=java.base/java.lang=ALL-UNNAMED, --add-opens=java.base/java.util=ALL-UNNAMED]')
        file('build/test-results/test/TEST-sample.AccessTest.xml').text.contains('failures="0"')

        when:
        def replay = run(':test')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':test').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'application and JavaExec follow directory and jar inputs but not dependsOn'() {
        given:
        application()
        append('build.gradle', '''
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            sourceSets.create('isolated')
            tasks.register('fromDirectory', JavaExec) {
                classpath = sourceSets.main.runtimeClasspath
                mainClass = 'sample.Main'
            }
            tasks.register('fromJar', JavaExec) {
                classpath = files(tasks.named('jar'))
                mainClass = 'sample.Main'
            }
            tasks.register('unrelated', JavaExec) {
                classpath = sourceSets.isolated.runtimeClasspath
                mainClass = 'isolated.Main'
                dependsOn tasks.named('classes')
            }
            application.applicationDefaultJvmArgs = ['-Dexisting.option=retained']
        ''')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) throws Exception {
                    String.class.getDeclaredField("value").setAccessible(true);
                    System.out.println("opened java.lang");
                }
            }
        ''')
        write('src/isolated/java/isolated/Main.java', '''
            package isolated;
            public class Main {
                public static void main(String[] args) throws Exception {
                    if (String.class.getDeclaredField("value").trySetAccessible()) {
                        throw new AssertionError("Unrelated source set received a grant");
                    }
                    System.out.println("isolated");
                }
            }
        ''')

        when:
        def result = run(':run', ':fromDirectory', ':fromJar', ':unrelated', ':installDist')

        then:
        result.output.count('opened java.lang') == 3
        result.output.contains('isolated')
        file('build/scripts/library').text.contains('--add-opens=java.base/java.lang=ALL-UNNAMED')
        file('build/scripts/library.bat').text.contains('--add-opens=java.base/java.lang=ALL-UNNAMED')
        file('build/scripts/library').text.contains('-Dexisting.option=retained')

        when:
        def command = new ProcessBuilder(file('build/install/library/bin/library').absolutePath).redirectErrorStream(true)
        command.environment().put('JAVA_HOME', System.getProperty('java.home'))
        def process = command.start()
        def output = process.inputStream.text

        then:
        process.waitFor() == 0
        output.contains('opened java.lang')

        when:
        def replay = run(':run', ':fromDirectory', ':fromJar', ':unrelated', ':installDist')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.count('opened java.lang') == 3
        replay.task(':startScripts').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'named module grants work for compilation application and jar execution [generated: #generated]'() {
        given:
        application()
        append('build.gradle', '''
            application.mainModule = 'example.application'
            sourceSets.main.javaAccess {
                exports('java.base', 'jdk.internal.misc', 'example.application')
                opens('java.base', 'java.lang', 'example.application')
            }
            tasks.register('fromJar', JavaExec) {
                classpath = files(tasks.named('jar'))
                mainModule = 'example.application'
                mainClass = 'sample.Main'
            }
        ''')
        if (generated) {
            write('settings.gradle', "rootProject.name = 'application'")
            append('build.gradle', '''
                group = 'example'
            ''')
        } else {
            write('src/main/java/module-info.java', 'module example.application {}')
        }
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) throws Exception {
                    jdk.internal.misc.Unsafe.getUnsafe();
                    String.class.getDeclaredField("value").setAccessible(true);
                    System.out.println(Main.class.getModule().getName());
                }
            }
        ''')

        when:
        def result = run(':run', ':fromJar')

        then:
        result.output.count('example.application') == 2

        when:
        def replay = run(':run', ':fromJar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.count('example.application') == 2

        where:
        generated << [false, true]
    }

    def 'all four grants are projected by phase even before outputs exist'() {
        given:
        application()
        append('build.gradle', '''
            sourceSets.main.javaAccess {
                exports('java.base', 'jdk.internal.misc', 'example.library')
                opens('java.base', 'java.lang', 'example.mapper')
                nativeAccess('example.nativebridge')
                nativeAccess('example.secondbridge')
                finalFieldMutation('example.mapper')
                finalFieldMutation('example.othermapper')
            }
            tasks.withType(JavaCompile).configureEach {
                onlyIf { task ->
                    println('ACCESS ' + task.name + '=' + task.options.allCompilerArgs)
                    false
                }
            }
            tasks.withType(JavaExec).configureEach {
                onlyIf { task ->
                    println('ACCESS ' + task.name + '=' + task.jvmArgumentProviders.collectMany { it.asArguments().toList() })
                    false
                }
            }
        ''')

        when:
        def result = run(':run')

        then:
        result.output.contains('ACCESS compileJava=[--add-exports=java.base/jdk.internal.misc=example.library]')
        result.output.contains('ACCESS run=[--add-exports=java.base/jdk.internal.misc=example.library, --add-opens=java.base/java.lang=example.mapper, --enable-native-access=example.nativebridge,example.secondbridge, --enable-final-field-mutation=example.mapper,example.othermapper]')
        !file('build/classes/java/main').exists()
    }

    def 'Kotlin DSL accessors support provider values and source sets created later'() {
        given:
        write('settings.gradle.kts', 'rootProject.name = "library"')
        write('build.gradle.kts', '''
            plugins {
                id("com.netflix.nebula.java-module")
                application
            }
            application { mainClass.set("sample.Main") }
            sourceSets {
                main {
                    javaAccess {
                        nativeAccess.add(providers.gradleProperty("recipient").orElse("ALL-UNNAMED"))
                    }
                }
                create("isolated") {
                    javaAccess { opens("java.base", "java.util", "ALL-UNNAMED") }
                }
            }
            tasks.named<JavaExec>("run") {
                onlyIf {
                    println("ACCESS run=" + jvmArgumentProviders.flatMap { it.asArguments() }
                        .filter { it.startsWith("--enable-native-access=") })
                    false
                }
            }
            tasks.register<JavaExec>("isolated") {
                classpath = sourceSets["isolated"].runtimeClasspath
                mainClass.set("isolated.Main")
                onlyIf {
                    println("ACCESS isolated=" + jvmArgumentProviders.flatMap { it.asArguments() })
                    false
                }
            }
        ''')
        write('src/main/java/sample/Main.java', 'package sample; public class Main {}')
        write('src/isolated/java/isolated/Main.java', 'package isolated; public class Main {}')

        when:
        def result = run(':run', ':isolated')

        then:
        result.output.contains('ACCESS run=[--enable-native-access=ALL-UNNAMED]')
        result.output.contains('ACCESS isolated=[--add-opens=java.base/java.util=ALL-UNNAMED]')

        when:
        def replay = run(':run', ':isolated')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('ACCESS run=[--enable-native-access=ALL-UNNAMED]')

        when:
        def changed = run(':run', ':isolated', '-Precipient=example.nativebridge')

        then:
        changed.output.contains('ACCESS run=[--enable-native-access=example.nativebridge]')
    }

    def 'metadata is generated as resources without realizing unused archive tasks'() {
        given:
        application()
        append('build.gradle', '''
            sourceSets.main.javaAccess {
                opens('java.base', 'java.util', 'ALL-UNNAMED')
                opens('java.base', 'java.lang', 'ALL-UNNAMED')
                opens('java.base', 'java.lang', 'ALL-UNNAMED')
                nativeAccess('example.nativebridge')
            }
            sourceSets.test.javaAccess.opens('java.base', 'java.io', 'ALL-UNNAMED')
            tasks.register('unusedJar', Jar) {
                throw new GradleException('unused archive was realized')
            }
            tasks.register('unusedCompile', JavaCompile) {
                throw new GradleException('unused compiler was realized')
            }
        ''')

        when:
        def result = run(':jar', ':processTestResources')
        def resource = file('build/resources/main/META-INF/com.netflix.module.ModuleRuntimeAccess.properties')
        def properties = new Properties()
        resource.withInputStream { properties.load(it) }
        def bytes = resource.bytes

        then:
        result.task(':generateJavaAccessMetadata').outcome == TaskOutcome.SUCCESS
        result.task(':generateTestJavaAccessMetadata').outcome == TaskOutcome.SUCCESS
        properties.getProperty('add-opens') == 'java.base/java.lang=ALL-UNNAMED java.base/java.util=ALL-UNNAMED'
        properties.getProperty('enable-native-access') == 'example.nativebridge'
        !resource.text.contains('java.io')
        new java.util.jar.JarFile(file('build/libs/library.jar')).withCloseable { jar ->
            jar.getInputStream(jar.getJarEntry('META-INF/com.netflix.module.ModuleRuntimeAccess.properties')).bytes
        } == bytes

        when:
        def replay = run(':jar', ':processTestResources')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateJavaAccessMetadata').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':jar').outcome == TaskOutcome.UP_TO_DATE
        resource.bytes == bytes
    }

    def 'dependency metadata requires authorization before launching modules'() {
        given:
        modularDependency()
        append('build.gradle', '''
            sourceSets.create('unrelated')
            sourceSets.unrelated.javaAccess.opens('java.base', 'java.lang', 'example.library')
        ''')

        when:
        def result = accessRunner([':run'] as String[]).buildAndFail()

        then:
        result.output.contains('Unsatisfied module runtime access requirements')
        result.output.contains('producer.jar')
        result.output.contains('--add-opens=java.base/java.lang=example.library')
        !result.output.contains('APPLICATION STARTED')

        when:
        append('build.gradle', "sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'example.library')")
        def authorized = run(':run', ':installDist')

        then:
        authorized.output.contains('APPLICATION STARTED')
        file('build/scripts/library').text.contains('--add-opens=java.base/java.lang=example.library')

        when:
        def replay = run(':run', ':installDist')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('APPLICATION STARTED')
        replay.task(':startScripts').outcome == TaskOutcome.UP_TO_DATE

        when:
        append('producer/build.gradle', "sourceSets.main.javaAccess.opens('java.base', 'java.util', 'example.library')\n")
        def changed = accessRunner([':startScripts'] as String[]).buildAndFail()

        then:
        changed.output.contains('--add-opens=java.base/java.util=example.library')
        changed.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'runtime filtering uses the consumer toolchain for multi release identities'() {
        given:
        modularDependency()
        append('build.gradle', '\njava.toolchain.languageVersion = JavaLanguageVersion.of(25)\n')
        append('producer/build.gradle', '''
            java.toolchain.languageVersion = JavaLanguageVersion.of(25)
            tasks.jar {
                manifest.attributes('Automatic-Module-Name': 'example.automatic', 'Multi-Release': 'true')
                eachFile {
                    if (it.path == 'module-info.class') {
                        it.path = 'META-INF/versions/25/module-info.class'
                    }
                }
            }
        ''')

        when:
        def missing = accessRunner([':run', ':startScripts'] as String[]).buildAndFail()

        then:
        missing.output.contains('Unsatisfied module runtime access requirements for :run')
        missing.output.contains('Unsatisfied module runtime access requirements for :startScripts')
        missing.output.contains('--add-opens=java.base/java.lang=example.library')

        when:
        append('build.gradle', """
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'example.library')
        """)
        def authorized = run(':run', ':startScripts')
        def replay = run(':run', ':startScripts')

        then:
        authorized.output.contains('APPLICATION STARTED')
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('APPLICATION STARTED')
    }

    def 'classpath dependencies do not require named module authorization'() {
        given:
        modularDependency()
        assert file('producer/src/main/java/module-info.java').delete()
        append('producer/build.gradle', '''
            java.modularity.inferModulePath = false
            tasks.named('jar', Jar) {
                manifest.attributes.remove('Automatic-Module-Name')
            }
        ''')
        write('src/main/java/module-info.java', 'module example.application {}')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) { System.out.println("APPLICATION STARTED"); }
            }
        ''')

        expect:
        run(':run', ':startScripts').output.contains('APPLICATION STARTED')
        run(':run', ':startScripts').output.contains('Configuration cache entry reused')
    }

    def 'requirements for recipients absent from the module path do not block execution'() {
        given:
        modularDependency()
        append('producer/build.gradle', """
            sourceSets.main.javaAccess.opens('java.base', 'java.util', 'example.absent')
        """)
        append('build.gradle', """
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'example.library')
        """)

        expect:
        run(':run', ':startScripts').output.contains('APPLICATION STARTED')
    }

    def 'separate dependency resources retain requirements for modules in classes directories'() {
        given:
        modularDependency()
        append('producer/build.gradle', '''
            configurations { directoryElements { canBeResolved = false } }
            artifacts {
                add('directoryElements', tasks.named('compileJava').flatMap { it.destinationDirectory })
                add('directoryElements', tasks.named('processResources').map { it.destinationDir }) {
                    builtBy tasks.named('processResources')
                }
            }
        ''')
        append('build.gradle', '''
            configurations { directoryRuntime { canBeConsumed = false } }
            dependencies {
                directoryRuntime project(path: ':producer', configuration: 'directoryElements')
            }
            tasks.register('fromDirectories', JavaExec) {
                classpath = sourceSets.main.output + configurations.directoryRuntime
                mainModule = 'example.application'
                mainClass = 'sample.Main'
            }
        ''')

        when:
        def missing = accessRunner([':fromDirectories'] as String[]).buildAndFail()

        then:
        missing.output.contains('Unsatisfied module runtime access requirements for :fromDirectories')
        missing.output.contains('producer/build/resources/main requires:')
        missing.output.contains('--add-opens=java.base/java.lang=example.library')
        !missing.output.contains('APPLICATION STARTED')

        when:
        append('build.gradle', """
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'example.library')
        """)
        def authorized = run(':fromDirectories')
        def replay = run(':fromDirectories')

        then:
        authorized.output.contains('APPLICATION STARTED')
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('APPLICATION STARTED')
    }

    def 'script generation checks dependency requirements without blocking library packaging'() {
        given:
        modularDependency()

        expect:
        run(':jar').task(':jar').outcome == TaskOutcome.SUCCESS

        when:
        def result = accessRunner([':startScripts'] as String[]).buildAndFail()

        then:
        result.output.contains('Unsatisfied module runtime access requirements')
        result.output.contains('--add-opens=java.base/java.lang=example.library')

        when:
        append('build.gradle', '''
            application.applicationDefaultJvmArgs = ['--add-opens', 'java.base/java.lang=example.library']
        ''')
        def authorized = run(':run', ':startScripts')

        then:
        authorized.output.contains('APPLICATION STARTED')
        authorized.task(':startScripts').outcome == TaskOutcome.SUCCESS
    }

    def 'runtime argument providers count as explicit authorization'() {
        given:
        modularDependency()
        append('build.gradle', '''
            class ExplicitAccess implements CommandLineArgumentProvider {
                @Input List<String> arguments = ['--add-opens=java.base/java.lang=example.library']
                Iterable<String> asArguments() { arguments }
            }
            tasks.named('run', JavaExec) {
                jvmArgumentProviders.add(new ExplicitAccess())
            }
        ''')

        expect:
        run(':run').output.contains('APPLICATION STARTED')
        run(':run').output.contains('Configuration cache entry reused')
    }

    def 'modular tests require authorization without granting access to the application'() {
        given:
        modularDependency()
        append('build.gradle', '''
            repositories { mavenCentral() }
            dependencies {
                testImplementation platform('org.junit:junit-bom:5.14.3')
                testImplementation 'org.junit.jupiter:junit-jupiter'
                testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
            }
            tasks.test { useJUnitPlatform() }
        ''')
        write('src/test/java/module-info.java', '''
            open module example.tests {
                requires example.application;
                requires example.library;
                requires org.junit.jupiter.api;
            }
        ''')
        write('src/test/java/testing/AccessTest.java', '''
            package testing;
            import org.junit.jupiter.api.Test;
            public class AccessTest {
                @Test void dependencyAccess() throws Exception {
                    example.Library.open();
                }
            }
        ''')

        when:
        def missing = accessRunner([':test'] as String[]).buildAndFail()

        then:
        missing.output.contains('Unsatisfied module runtime access requirements for :test')
        missing.output.contains('--add-opens=java.base/java.lang=example.library')
        !file('build/test-results/test/TEST-testing.AccessTest.xml').exists()

        when:
        append('build.gradle', "sourceSets.test.javaAccess.opens('java.base', 'java.lang', 'example.library')\n")
        def authorized = run(':test')

        then:
        authorized.task(':test').outcome == TaskOutcome.SUCCESS
        file('build/test-results/test/TEST-testing.AccessTest.xml').text.contains('failures="0"')

        when:
        def replay = run(':test')
        def application = accessRunner([':run'] as String[]).buildAndFail()

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':test').outcome == TaskOutcome.UP_TO_DATE
        application.output.contains('Unsatisfied module runtime access requirements for :run')
    }

    private void modularDependency() {
        application()
        append('settings.gradle', "\ninclude('producer')\n")
        append('build.gradle', '''
            dependencies { implementation project(':producer') }
            application.mainModule = 'example.application'
        ''')
        write('src/main/java/module-info.java', 'module example.application { requires example.library; }')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) throws Exception {
                    example.Library.open();
                    System.out.println("APPLICATION STARTED");
                }
            }
        ''')
        write('producer/build.gradle', '''
            plugins {
                id 'java-library'
                id 'com.netflix.nebula.java-module'
            }
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'example.library')
        ''')
        write('producer/src/main/java/module-info.java', 'module example.library { exports example; }')
        write('producer/src/main/java/example/Library.java', '''
            package example;
            public class Library {
                public static void open() throws Exception {
                    String.class.getDeclaredField("value").setAccessible(true);
                }
            }
        ''')
    }

    @Override
    protected BuildResult run(String... tasks) {
        accessRunner(tasks).build()
    }

    private GradleRunner accessRunner(String[] tasks) {
        GradleRunner.create()
            .withProjectDir(directory)
            .withPluginClasspath()
            .withArguments((tasks.toList() + [
                '--configuration-cache', '--configuration-cache-problems=fail',
                '-Dorg.gradle.unsafe.isolated-projects=true', '--no-watch-fs',
                "-Dorg.gradle.java.home=${System.getProperty('java.home')}",
                '--stacktrace', '--max-workers=2'
            ]).collect { it.toString() })
    }

    private void application() {
        write('settings.gradle', "rootProject.name = 'library'")
        write('build.gradle', '''
            plugins {
                id 'application'
                id 'com.netflix.nebula.java-module'
            }
            application { mainClass = 'sample.Main' }
        ''')
        write('src/main/java/sample/Main.java', 'package sample; public class Main {}')
    }
}
