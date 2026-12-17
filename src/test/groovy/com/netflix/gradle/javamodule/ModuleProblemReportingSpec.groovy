/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import groovy.json.JsonSlurper
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.jspecify.annotations.NullMarked

@NullMarked
class ModuleProblemReportingSpec extends PluginFixture {
    def 'lenient generation reports advice at the task boundary: #reason'() {
        given:
        library()
        append('build.gradle', configuration)
        module('first', '1.0', 'fixture.duplicate')
        module('second', '1.0', 'fixture.duplicate')
        if (reason == 'empty sources') {
            assert file('src/main/java/sample/Library.java').delete()
        }

        when:
        def result = run('generateModuleInfo')
        def problems = moduleProblems()

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        !result.output.contains('Module descriptor withheld:')
        problems.size() == 1
        problems[0].problemId*.name == ['com.netflix.nebula.java-module', 'module-not-ready']
        problems[0].severity == 'ADVICE'
        problems[0].contextualLabel.contains('com.example.library')
        problems[0].problemDetails.contains(detail)
        problems[0].locations.any { it.taskPath == ':generateModuleInfo' }
        problems[0].locations.any { it.path?.endsWith('build/reports/java-module/main.txt') }
        problems[0].solutions
        def readiness = file('build/reports/java-module/main.txt').text
        readiness.startsWith('unready\n')
        readiness.contains(detail)
        !file('build/generated/sources/module-info/main/module-info.java').exists()

        when:
        def replay = run('generateModuleInfo')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        file('build/reports/java-module/main.txt').text == readiness

        where:
        reason          | configuration                                                                                                                  | detail
        'access'        | "sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'ALL-UNNAMED')"                                                        | 'sourceSets.main.javaAccess'
        'inventory'     | "dependencies { implementation files('repo/fixture/first/1.0/first-1.0.jar', 'repo/fixture/second/1.0/second-1.0.jar') }"          | 'Duplicate module name'
        'compiler'      | "java.modularity.descriptor.requires('java.logging'); tasks.compileJava.options.compilerArgs.add('--limit-modules=java.base')"   | 'java.logging'
        'target'        | 'tasks.compileJava.options.release = 8'                                                                                          | 'target of Java 9 or newer'
        'empty sources' | ''                                                                                                                             | 'No compiled packages were found'
    }

    def 'lenient graph analysis captures diagnostics without native compiler errors: #mode'() {
        given:
        library()
        append('build.gradle', """
            java.modularity.descriptor.requires('java.logging')
            tasks.compileJava {
                ${configuration}
                options.compilerArgs.add('--limit-modules=java.base')
            }
        """)

        when:
        def result = run('generateModuleInfo')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        !result.output.contains('error: module not found')
        def problems = allProblems()
        problems.size() == 1
        problems[0].problemId.last().name == 'module-not-ready'
        problems[0].severity == 'ADVICE'
        problems[0].problemDetails.contains('module not found: java.logging')
        problems[0].problemDetails.contains('module-info.java:')
        file('build/reports/java-module/main.txt').text.contains('module not found: java.logging')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/module-info/main/classes').exists()
        file('build/classes/java/main/sample/Library.class').isFile()
        !file('build/classes/module-info/module-info.class').exists()
        run('generateModuleInfo').output.contains('Configuration cache entry reused')

        where:
        mode           | configuration
        'compiler API' | 'options.fork = false'
        'daemon'       | 'options.fork = true'
        'command line' | 'options.fork = true; options.forkOptions.executable = javaCompiler.get().executablePath.asFile.absolutePath'
    }

    def 'graph analysis retains warnings that explain a Werror readiness failure'() {
        given:
        library()
        module('dependency', '1.0', 'fixture.dependency')
        append('build.gradle', '''
            dependencies { implementation files('repo/fixture/dependency/1.0/dependency-1.0.jar') }
            tasks.compileJava.options.compilerArgs.addAll(['-Xlint:requires-automatic', '-Werror'])
        ''')

        when:
        def result = run('generateModuleInfo')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        def problems = allProblems()
        problems.size() == 1
        problems[0].severity == 'ADVICE'
        problems[0].problemDetails.contains('requires directive for an automatic module')
        problems[0].problemDetails.contains('warnings found and -Werror specified')
        file('build/reports/java-module/main.txt').text.contains('warnings found and -Werror specified')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
    }

    def 'strict graph analysis reports only the readiness error and preserves source: #mode'() {
        given:
        library()
        def original = 'module original.library { exports sample; }\n'
        write('src/main/java/module-info.java', original)
        append('build.gradle', """
            java.modularity.descriptor.requires('java.logging')
            tasks.compileJava {
                ${configuration}
                options.compilerArgs.add('--limit-modules=java.base')
            }
        """)

        when:
        run('updateModuleInfo')

        then:
        def failure = thrown(UnexpectedBuildFailure)
        !failure.buildResult.output.contains('error: module not found')
        def problems = allProblems()
        problems.size() == 1
        problems[0].problemId.last().name == 'module-not-ready'
        problems[0].severity == 'ERROR'
        problems[0].problemDetails.contains('module not found: java.logging')
        file('build/reports/java-module/update.txt').text.contains('module not found: java.logging')
        file('src/main/java/module-info.java').text == original
        !file('build/module-info/update/classes').exists()

        when:
        run('updateModuleInfo')

        then:
        def replay = thrown(UnexpectedBuildFailure)
        replay.buildResult.output.contains('Configuration cache entry reused')
        allProblems()*.severity == ['ERROR']
        file('src/main/java/module-info.java').text == original

        where:
        mode           | configuration
        'compiler API' | 'options.fork = false'
        'daemon'       | 'options.fork = true'
        'command line' | 'options.fork = true; options.forkOptions.executable = javaCompiler.get().executablePath.asFile.absolutePath'
    }

    def 'fixing access declarations permits adoption without reporting a problem'() {
        given:
        library()
        append('build.gradle', '''
            sourceSets.main.javaAccess.nativeAccess.add(providers.gradleProperty('recipient').orElse('ALL-UNNAMED'))
        ''')

        when:
        run('generateModuleInfo')

        then:
        moduleProblems()*.severity == ['ADVICE']

        when:
        run('generateModuleInfo', '-Precipient=com.example.library')

        then:
        moduleProblems().isEmpty()
        file('build/reports/java-module/main.txt').text == 'ready\ncom.example.library\n'
        file('build/generated/sources/module-info/main/module-info.java').isFile()
        run('generateModuleInfo', '-Precipient=com.example.library').output.contains('Configuration cache entry reused')
    }

    def 'strict generation reports an error and preserves the source descriptor: #task'() {
        given:
        library()
        def original = 'module original.library { exports sample; }\n'
        write('src/main/java/module-info.java', original)
        append('build.gradle', '''
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            tasks.named('generateModuleInfo') { failOnUnready = true }
        ''')

        when:
        run(task)

        then:
        def failure = thrown(UnexpectedBuildFailure)
        failure.buildResult.output.contains('Module descriptor is required but the project is not ready')
        def problems = moduleProblems()
        problems.size() == 1
        problems[0].severity == 'ERROR'
        problems[0].problemId.last().name == 'module-not-ready'
        problems[0].problemDetails.contains('sourceSets.main.javaAccess')
        problems[0].problemDetails.contains('--add-opens=java.base/java.lang=ALL-UNNAMED')
        problems[0].locations.any { it.taskPath == ':' + task }
        file('build/reports/java-module/' + output + '.txt').text.startsWith('unready\n')
        file('src/main/java/module-info.java').text == original

        when:
        run(task)

        then:
        def replay = thrown(UnexpectedBuildFailure)
        replay.buildResult.output.contains('Configuration cache entry reused')
        moduleProblems()*.severity == ['ERROR']
        file('src/main/java/module-info.java').text == original

        where:
        task                 | output
        'generateModuleInfo' | 'main'
        'updateModuleInfo'   | 'update'
    }

    def 'disabled inference reports no problem even with empty sources: #empty'() {
        given:
        library()
        append('build.gradle', '''
            java.modularity.inferModulePath = false
            sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'ALL-UNNAMED')
        ''')
        if (empty) {
            assert file('src/main/java/sample/Library.java').delete()
        }

        when:
        def result = run('generateModuleInfo')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        moduleProblems().isEmpty()
        file('build/reports/java-module/main.txt').text == 'disabled\nModule-path inference is disabled.\n'
        !result.output.contains('Module descriptor withheld:')
        run('generateModuleInfo').output.contains('Configuration cache entry reused')

        where:
        empty << [false, true]
    }

    def 'generation and application share live canonical access projections'() {
        given:
        library()
        append('build.gradle', '''
            def access = sourceSets.main.javaAccess
            tasks.register('projection', WriteProperties) {
                destinationFile = layout.buildDirectory.file('projection.properties')
                property('compiler', access.compilerArguments.map { it.join(' ') })
                property('runtime', access.runtimeArguments.map { it.join(' ') })
            }
            access.exports('java.base', 'jdk.internal.misc', 'com.example.library')
            access.opens('java.base', 'java.lang', 'com.example.library')
            access.nativeAccess('ALL-UNNAMED')
            access.nativeAccess.add(providers.fileContents(layout.projectDirectory.file('recipient.txt')).asText.map { it.trim() })
            access.finalFieldMutation('example.second')
            access.finalFieldMutation('example.first')
        ''')
        write('recipient.txt', 'java.logging')

        when:
        def result = run('projection', 'generateModuleInfo')
        def projected = new Properties()
        file('build/projection.properties').withInputStream { projected.load(it) }

        then:
        result.tasks*.path.toSet() == [':projection', ':compileJava', ':generateJavaAccessMetadata', ':generateModuleInfo'].toSet()
        projected.compiler == '--add-exports=java.base/jdk.internal.misc=com.example.library'
        projected.runtime == '--add-exports=java.base/jdk.internal.misc=com.example.library --add-opens=java.base/java.lang=com.example.library --enable-native-access=ALL-UNNAMED,java.logging --enable-final-field-mutation=example.first,example.second'
        file('build/reports/java-module/main.txt').text.contains('--enable-native-access=ALL-UNNAMED,java.logging')

        when:
        def replay = run('projection', 'generateModuleInfo')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':projection').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE

        when:
        write('recipient.txt', 'java.base')
        run('projection', 'generateModuleInfo')
        file('build/projection.properties').withInputStream { projected.load(it) }

        then:
        projected.runtime.contains('--enable-native-access=ALL-UNNAMED,java.base')
        file('build/reports/java-module/main.txt').text.contains('--enable-native-access=ALL-UNNAMED,java.base')
        file('build/classes/java/main/sample/Library.class').isFile()
        !file('build/classes/module-info/module-info.class').exists()
        !file('build/resources/main').exists()
    }

    def 'runtime requirements report errors before execution and accept authorization: #task'() {
        given:
        write('settings.gradle', "rootProject.name = 'application'\ninclude('producer')")
        write('build.gradle', '''
            plugins {
                id 'application'
                id 'com.netflix.nebula.java-module'
            }
            application {
                mainModule = 'example.application'
                mainClass = 'sample.Main'
            }
            dependencies { implementation project(':producer') }
        ''')
        write('src/main/java/module-info.java', 'module example.application { requires example.library; }')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) { System.out.println("APPLICATION STARTED"); }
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
        write('producer/src/main/java/example/Library.java', 'package example; public class Library {}')

        when:
        run(task)

        then:
        def failure = thrown(UnexpectedBuildFailure)
        !failure.buildResult.output.contains('APPLICATION STARTED')
        def problems = moduleProblems()
        problems.size() == 1
        problems[0].problemId*.name == ['com.netflix.nebula.java-module', 'missing-runtime-access']
        problems[0].severity == 'ERROR'
        problems[0].contextualLabel.contains(':' + task)
        problems[0].locations.any { it.taskPath == ':' + task }
        problems[0].problemDetails.contains('producer')
        problems[0].problemDetails.contains('--add-opens=java.base/java.lang=example.library')
        problems[0].solutions.any { it.contains('javaAccess') }

        when:
        append('build.gradle', "sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'example.library')\n")
        def authorized = run(task)

        then:
        authorized.task(':' + task).outcome == TaskOutcome.SUCCESS
        moduleProblems().isEmpty()
        run(task).output.contains('Configuration cache entry reused')

        where:
        task << ['run', 'startScripts']
    }

    @Override
    protected BuildResult run(String... tasks) {
        file('build/reports/problems/problems-report.html').delete()
        super.run(tasks)
    }

    private List<Map> moduleProblems() {
        allProblems().findAll { problem ->
            problem.problemId.first().name == 'com.netflix.nebula.java-module'
        }
    }

    private List<Map> allProblems() {
        def report = file('build/reports/problems/problems-report.html')
        if (!report.isFile()) {
            return []
        }
        def json = report.text.split('// begin-report-data\n', 2)[1].split('// end-report-data', 2)[0]
        def data = new JsonSlurper().parseText(json)
        data.diagnostics
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
    }
}
