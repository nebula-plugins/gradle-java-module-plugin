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
class ClassPackagesSpec extends PluginFixture {
    def 'source changes that leave bytecode unchanged do not invalidate generation: Java #release'() {
        given:
        javaProject()
        write('source-template/sample/api/Library.java', 'package sample.api; public class Library {}')
        append('build.gradle', '''
            def directory = layout.buildDirectory.dir('generated/sources/library')
            def generate = tasks.register('generateLibrary', Copy) {
                from('source-template')
                into(directory)
            }
            def rewrite = tasks.register('rewriteGeneratedSources') {
                dependsOn(generate)
                inputs.property('comment', providers.gradleProperty('comment').orElse('first'))
                outputs.dir(directory)
                doLast { task ->
                    new File(task.outputs.files.singleFile, 'sample/api/Library.java')
                        .append(System.lineSeparator() + '// ' + task.inputs.properties.comment)
                }
            }
            sourceSets.main.java.srcDir(generate)
            tasks.named('compileJava') { dependsOn(rewrite) }
        ''')
        append('build.gradle', "\ntasks.named('compileJava') { options.release = ${release} }\n")

        when:
        def first = run('jar')

        then:
        first.task(':generateLibrary').outcome == TaskOutcome.SUCCESS
        first.task(':rewriteGeneratedSources').outcome == TaskOutcome.SUCCESS
        first.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        (release == 17 && compiledDescriptor().exports()*.source() == ['sample.api']) ||
            (release == 8 && !file('build/classes/module-info/module-info.class').exists())

        when:
        def changed = run('jar', '-Pcomment=second')

        then:
        changed.output.contains('Configuration cache entry reused')
        changed.task(':rewriteGeneratedSources').outcome == TaskOutcome.SUCCESS
        changed.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        file('build/generated/sources/library/sample/api/Library.java').text.endsWith('// second')

        where:
        release << [8, 17]
    }

    def 'class changes invalidate dependency analysis even within the same package'() {
        given:
        javaProject()
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library { public int value() { return 1; } }
        ''')
        run('jar')

        when:
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library { public int value() { return 2; } }
        ''')
        def content = run('jar')

        then:
        content.output.contains('Configuration cache entry reused')
        content.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        content.task(':compileJava').outcome == TaskOutcome.SUCCESS

        when:
        write('src/main/java/sample/api/Other.java', 'package sample.api; public class Other {}')
        def added = run('jar')

        then:
        added.output.contains('Configuration cache entry reused')
        added.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/classes/java/main/sample/api/Other.class').isFile()

        when:
        assert file('src/main/java/sample/api/Library.java').delete()
        assert file('src/main/java/sample/api/Other.java').delete()
        write('src/main/java/sample/other/Library.java', 'package sample.other; public class Library {}')
        def moved = run('jar')

        then:
        moved.output.contains('Configuration cache entry reused')
        moved.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().exports()*.source() == ['sample.other']
    }

    def 'package conventions use compiled packages and respect source exclusions'() {
        given:
        javaProject()
        append('build.gradle', '''
            sourceSets.main.java {
                setSrcDirs(['sources', 'sources/nested'])
                exclude('nested/**', 'ignored/**')
            }
        ''')
        write('sources/nested/sample/api/Library.java', 'package sample.api; public class Library {}')
        write('sources/ignored/Invalid.java', 'not Java source')
        write('sources/nested/ignored/Invalid.java', 'not Java source')

        when:
        run('jar')

        then:
        compiledDescriptor().exports()*.source() == ['sample.api']
        run('jar').output.contains('Configuration cache entry reused')
    }

    def 'removing every source removes descriptor outputs and adding a package restores them'() {
        given:
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
        run('jar')
        assert file('src/main/java/sample/api/Library.java').delete()

        when:
        def empty = run('jar')

        then:
        empty.output.contains('Configuration cache entry reused')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/module-info/main/module-info.java').exists()
        !file('build/classes/module-info/module-info.class').exists()

        when:
        write('src/main/java/sample/other/Library.java', 'package sample.other; public class Library {}')
        def restored = run('jar')

        then:
        restored.output.contains('Configuration cache entry reused')
        restored.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().exports()*.source() == ['sample.other']
    }

    def 'generation accepts provider backed package selections'() {
        given:
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
        write('src/main/java/sample/internal/Implementation.java', 'package sample.internal; public class Implementation {}')
        append('build.gradle', '''
            tasks.named('generateModuleInfo') {
                packages = providers.gradleProperty('selectedPackage').map { [it] as Set }
            }
        ''')

        when:
        def result = run('generateModuleInfo', '-PselectedPackage=sample.api')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/generated/sources/module-info/main/module-info.java').text.contains('exports sample.api;')
        !file('build/generated/sources/module-info/main/module-info.java').text.contains('exports sample.internal;')
        run('generateModuleInfo', '-PselectedPackage=sample.api').output.contains('Configuration cache entry reused')
    }
}
