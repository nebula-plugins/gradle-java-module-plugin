/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.jspecify.annotations.NullMarked

@NullMarked
class JavaAccessConfigurationSpec extends PluginFixture {
    def 'access actions are available without imports [#dsl]'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        if (dsl == 'Kotlin') {
            write('build.gradle.kts', '''
                plugins {
                    `java-library`
                    id("com.netflix.nebula.java-module")
                }
                val access = sourceSets.create("permissions").javaAccess
                tasks.register<JavaExec>("unused") { error("unused task realized") }
                tasks.withType<JavaExec>().configureEach(access.configureAccess)
                tasks.withType<JavaExec>().configureEach(access.configureAccess)
                access.opens("java.base", "java.lang", "ALL-UNNAMED")
                tasks.register<JavaExec>("probe") {
                    classpath = sourceSets.main.get().output
                    mainClass.set("sample.Main")
                }
            ''')
        } else {
            write('build.gradle', '''
                plugins {
                    id 'java-library'
                    id 'com.netflix.nebula.java-module'
                }
                def access = sourceSets.create('permissions').javaAccess
                tasks.register('unused', JavaExec) { throw new GradleException('unused task realized') }
                tasks.withType(JavaExec).configureEach(access.configureAccess)
                tasks.withType(JavaExec).configureEach(access.configureAccess)
                access.opens('java.base', 'java.lang', 'ALL-UNNAMED')
                tasks.register('probe', JavaExec) {
                    classpath = sourceSets.main.output
                    mainClass = 'sample.Main'
                }
            ''')
        }
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) throws Exception {
                    String.class.getDeclaredField("value").setAccessible(true);
                    System.out.println("access granted");
                }
            }
        ''')

        expect:
        run('probe').output.contains('access granted')
        def replay = run('probe')
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('access granted')

        where:
        dsl << ['Groovy', 'Kotlin']
    }

    def 'runtime collections compose live specifications without realizing unused tasks [#dsl]'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        if (dsl == 'Kotlin') {
            write('build.gradle.kts', '''
                import com.netflix.gradle.javaaccess.JavaAccessSpec
                plugins {
                    `java-library`
                    id("com.netflix.nebula.java-module")
                }
                val first = objects.newInstance<JavaAccessSpec>()
                val second = sourceSets.create("permissions").javaAccess
                first.opens("java.base", "java.lang", "ALL-UNNAMED")
                tasks.register<JavaExec>("unusedBefore") { error("unused task realized") }
                tasks.withType<JavaExec>().configureEach(first.configureAccess)
                tasks.withType<JavaExec>().configureEach(first.configureAccess)
                tasks.withType<JavaExec>().configureEach(second.configureAccess)
                tasks.register<JavaExec>("unusedAfter") { error("unused task realized") }
                tasks.register<JavaExec>("probe") {
                    classpath = sourceSets.main.get().output
                    mainClass.set("sample.Main")
                    jvmArgs("-Dexisting=retained", "--add-opens=java.base/java.io=ALL-UNNAMED")
                    doFirst {
                        val task = this as JavaExec
                        println("GRANTS=" + task.jvmArgumentProviders.flatMap { it.asArguments() })
                    }
                }
                second.opens("java.base", "java.util", "ALL-UNNAMED")
                second.nativeAccess.add(providers.fileContents(layout.projectDirectory.file("grants.txt")).asText.map { it.trim() })
            ''')
        } else {
            write('build.gradle', '''
                import com.netflix.gradle.javaaccess.JavaAccessSpec
                plugins {
                    id 'java-library'
                    id 'com.netflix.nebula.java-module'
                }
                def first = objects.newInstance(JavaAccessSpec)
                def second = sourceSets.create('permissions').javaAccess
                first.opens('java.base', 'java.lang', 'ALL-UNNAMED')
                tasks.register('unusedBefore', JavaExec) { throw new GradleException('unused task realized') }
                tasks.withType(JavaExec).configureEach(first.configureAccess)
                tasks.withType(JavaExec).configureEach(first.configureAccess)
                tasks.withType(JavaExec).configureEach(second.configureAccess)
                tasks.register('unusedAfter', JavaExec) { throw new GradleException('unused task realized') }
                tasks.register('probe', JavaExec) {
                    classpath = sourceSets.main.output
                    mainClass = 'sample.Main'
                    jvmArgs('-Dexisting=retained', '--add-opens=java.base/java.io=ALL-UNNAMED')
                    doFirst { task -> println('GRANTS=' + task.jvmArgumentProviders.collectMany { it.asArguments().toList() }) }
                }
                second.opens('java.base', 'java.util', 'ALL-UNNAMED')
                second.nativeAccess.add(providers.fileContents(layout.projectDirectory.file('grants.txt')).asText.map { it.trim() })
            ''')
        }
        write('grants.txt', 'java.base')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) throws Exception {
                    String.class.getDeclaredField("value").setAccessible(true);
                    java.io.File.class.getDeclaredField("path").setAccessible(true);
                    System.out.println("existing=" + System.getProperty("existing"));
                }
            }
        ''')

        when:
        def result = run('probe')

        then:
        result.output.contains('existing=retained')
        result.output.contains('GRANTS=[--add-opens=java.base/java.lang=ALL-UNNAMED, --add-opens=java.base/java.util=ALL-UNNAMED, --enable-native-access=java.base]')
        !result.tasks*.path.any { it.contains('Permissions') }

        when:
        def replay = run('probe')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('existing=retained')

        when:
        write('grants.txt', 'java.logging')
        def changed = run('probe')

        then:
        changed.output.contains('GRANTS=[--add-opens=java.base/java.lang=ALL-UNNAMED, --add-opens=java.base/java.util=ALL-UNNAMED, --enable-native-access=java.logging]')
        !changed.output.contains('--enable-native-access=java.base')
        changed.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE

        where:
        dsl << ['Groovy', 'Kotlin']
    }

    def 'compiler actions supply exports without runtime grants'() {
        given:
        accessProject()
        append('build.gradle', '''
            def access = sourceSets.create('permissions').javaAccess
            tasks.register('unusedCompile', JavaCompile) { throw new GradleException('unused compiler realized') }
            tasks.withType(JavaCompile).configureEach(access.configureAccess)
            tasks.register('probe', JavaCompile) { compile ->
                source = files('src/custom/java')
                classpath = files()
                destinationDirectory = layout.buildDirectory.dir('custom-classes')
                options.compilerArgs.add('-Xlint:deprecation')
                access.configureAccess.execute(compile)
                doFirst { task -> println('GRANTS=' + task.options.allCompilerArgs) }
            }
            access.exports('java.base', 'jdk.internal.misc', 'ALL-UNNAMED')
            access.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            access.nativeAccess('ALL-UNNAMED')
            access.finalFieldMutation('ALL-UNNAMED')
        ''')
        write('src/custom/java/sample/Library.java', '''
            package sample;
            public class Library { public Object unsafe() { return jdk.internal.misc.Unsafe.getUnsafe(); } }
        ''')

        when:
        def result = run('probe')

        then:
        result.output.contains('GRANTS=[-Xlint:deprecation, --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED]')
        file('build/custom-classes/sample/Library.class').isFile()
        result.tasks*.path == [':probe']

        when:
        def replay = run('probe')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':probe').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'test tasks receive all runtime grants through the same adapter'() {
        given:
        accessProject()
        append('build.gradle', '''
            def access = objects.newInstance(com.netflix.gradle.javaaccess.JavaAccessSpec)
            tasks.withType(Test).configureEach(access.configureAccess)
            tasks.register('unusedTest', Test) { throw new GradleException('unused test realized') }
            tasks.named('test', Test) { test ->
                modularity.inferModulePath = false
                access.configureAccess.execute(test)
                onlyIf { task ->
                    println('GRANTS=' + task.jvmArgumentProviders.collectMany { it.asArguments().toList() })
                    false
                }
            }
            access.exports('java.base', 'jdk.internal.misc', 'example.recipient')
            access.opens('java.base', 'java.lang', 'example.recipient')
            access.nativeAccess('example.recipient')
            access.finalFieldMutation('example.recipient')
        ''')

        when:
        def result = run('test')

        then:
        result.output.contains('GRANTS=[--add-exports=java.base/jdk.internal.misc=example.recipient, --add-opens=java.base/java.lang=example.recipient, --enable-native-access=example.recipient, --enable-final-field-mutation=example.recipient]')
        result.task(':test').outcome == TaskOutcome.SKIPPED
        run('test').output.contains('Configuration cache entry reused')
    }

    def 'script collections compose specifications and preserve existing defaults'() {
        given:
        accessProject()
        append('build.gradle', '''
            def first = objects.newInstance(com.netflix.gradle.javaaccess.JavaAccessSpec)
            def second = sourceSets.create('permissions').javaAccess
            tasks.register('unusedScripts', CreateStartScripts) { throw new GradleException('unused scripts realized') }
            tasks.register('probe', CreateStartScripts) { scripts ->
                applicationName = 'custom'
                mainClass = 'sample.Main'
                classpath = files(tasks.named('jar'))
                outputDir = layout.buildDirectory.dir('custom-scripts').get().asFile
                defaultJvmOpts = ['-Dexisting=retained', '--add-opens=java.base/java.io=ALL-UNNAMED']
                first.configureAccess.execute(scripts)
            }
            tasks.withType(CreateStartScripts).configureEach(first.configureAccess)
            tasks.withType(CreateStartScripts).configureEach(second.configureAccess)
            first.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            first.nativeAccess('example.first')
            second.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            second.opens('java.base', 'java.util', 'ALL-UNNAMED')
            second.nativeAccess.add(providers.fileContents(layout.projectDirectory.file('grants.txt')).asText.map { it.trim() })
            second.finalFieldMutation('example.recipient')
        ''')
        write('grants.txt', 'example.second')
        write('src/main/java/sample/Main.java', 'package sample; public class Main {}')

        when:
        def result = run('probe')
        def unix = file('build/custom-scripts/custom').text
        def windows = file('build/custom-scripts/custom.bat').text

        then:
        result.task(':probe').outcome == TaskOutcome.SUCCESS
        [unix, windows].every { script ->
            script.contains('-Dexisting=retained') &&
                script.contains('--add-opens=java.base/java.io=ALL-UNNAMED') &&
                script.count('--add-opens=java.base/java.lang=ALL-UNNAMED') == 1 &&
                script.contains('--add-opens=java.base/java.util=ALL-UNNAMED') &&
                script.contains('--enable-native-access=example.first,example.second') &&
                script.contains('--enable-final-field-mutation=example.recipient')
        }
        !result.tasks*.path.any { it.contains('Permissions') }

        when:
        def replay = run('probe')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':probe').outcome == TaskOutcome.UP_TO_DATE

        when:
        write('grants.txt', 'example.third')
        def changed = run('probe')

        then:
        changed.task(':probe').outcome == TaskOutcome.SUCCESS
        file('build/custom-scripts/custom').text.contains('--enable-native-access=example.first,example.third')
        !file('build/custom-scripts/custom').text.contains('--enable-native-access=example.first,example.second')
    }

    def 'unsupported access tasks fail only when a task is realized'() {
        given:
        accessProject()
        append('build.gradle', '''
            def access = objects.newInstance(com.netflix.gradle.javaaccess.JavaAccessSpec)
            tasks.withType(Copy).configureEach(access.configureAccess)
            tasks.register('unsupported', Copy)
        ''')

        expect:
        run('help').task(':help').outcome == TaskOutcome.SUCCESS

        when:
        run('unsupported')

        then:
        def failure = thrown(UnexpectedBuildFailure)
        failure.buildResult.output.contains('Unsupported Java access task: :unsupported')
        failure.buildResult.output.contains('Expected JavaCompile, JavaForkOptions or CreateStartScripts')
    }

    def 'script defaults retain normal replacement semantics'() {
        given:
        accessProject()
        append('build.gradle', '''
            def access = objects.newInstance(com.netflix.gradle.javaaccess.JavaAccessSpec)
            access.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            tasks.register('probe', CreateStartScripts) { scripts ->
                applicationName = 'custom'
                mainClass = 'sample.Main'
                outputDir = layout.buildDirectory.dir('custom-scripts').get().asFile
                access.configureAccess.execute(scripts)
                defaultJvmOpts = ['-Dreplacement=retained']
            }
        ''')

        when:
        run('probe')

        then:
        def script = file('build/custom-scripts/custom').text
        script.contains('-Dreplacement=retained')
        !script.contains('--add-opens')
        run('probe').output.contains('Configuration cache entry reused')
    }

    private void accessProject() {
        write('settings.gradle', "rootProject.name = 'library'")
        write('build.gradle', '''
            plugins {
                id 'java-library'
                id 'com.netflix.nebula.java-module'
            }
        ''')
    }
}
