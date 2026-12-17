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
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

@NullMarked
class RuntimePreflightSpec extends PluginFixture {
    def 'transitive runtime requirements participate in readiness for #javaPlugin'() {
        given:
        library(javaPlugin)
        def runtime = module('runtime', '1.0', 'fixture.runtime')
        descriptor(runtime, 'fixture.runtime', ['fixture.missing'])
        module('bridge', '1.0', 'fixture.bridge')
        write('repo/fixture/bridge/1.0/bridge-1.0.pom', '''
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
            <artifactId>bridge</artifactId><version>1.0</version>
            <dependencies><dependency><groupId>fixture</groupId><artifactId>runtime</artifactId>
            <version>1.0</version></dependency></dependencies></project>
        ''')
        append('build.gradle', "dependencies { runtimeOnly 'fixture:bridge:1.0' }\n")

        when:
        def result = run('jar')

        then:
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().contains('Runtime module graph analysis failed')
        report().contains('fixture.missing')
        report().contains('fixture.runtime')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/module-info/module-info.class').exists()
        !file('build/module-info/main/module-info.java').text.contains('requires fixture.runtime')
        run('jar').output.contains('Configuration cache entry reused')

        where:
        javaPlugin << ['java', 'java-library']
    }

    def 'runtime artifact changes remove and restore descriptors without recompiling for #javaPlugin'() {
        given:
        library(javaPlugin)
        def runtime = file('libs/runtime.jar')
        descriptor(runtime, 'fixture.runtime')
        append('build.gradle', "dependencies { runtimeOnly files('libs/runtime.jar') }\n")
        run('jar')
        assert compiledDescriptor().name() == 'com.example.library'

        when:
        descriptor(runtime, 'fixture.runtime', ['fixture.missing'])
        def broken = run('jar')

        then:
        broken.output.contains('Configuration cache entry reused')
        broken.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        broken.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().contains('fixture.missing')
        !file('build/classes/module-info/module-info.class').exists()
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { it.getJarEntry('module-info.class') == null }

        when:
        descriptor(runtime, 'fixture.runtime')
        def repaired = run('jar')

        then:
        repaired.output.contains('Configuration cache entry reused')
        repaired.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE
        report().startsWith('ready\n')
        compiledDescriptor().name() == 'com.example.library'
        !compiledDescriptor().requires()*.name().contains('fixture.runtime')

        where:
        javaPlugin << ['java', 'java-library']
    }

    def 'runtime module path rejects #problem for #javaPlugin'() {
        given:
        library(javaPlugin)
        def runtime = file('libs/runtime.jar')
        descriptor(runtime, 'fixture.runtime', [], 0, problem == 'split packages' ? 'sample.api' : 'runtime.api')
        if (problem == 'duplicate module names') {
            descriptor(file('libs/duplicate.jar'), 'fixture.runtime', [], 0, 'another.api')
        }
        append('build.gradle', "dependencies { runtimeOnly fileTree(dir: 'libs', include: ['*.jar']) }\n")

        expect:
        run('jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().contains(problem == 'split packages' ? 'Split package' : 'Duplicate module name')
        !file('build/classes/module-info/module-info.class').exists()

        where:
        javaPlugin     | problem
        'java'         | 'split packages'
        'java-library' | 'split packages'
        'java'         | 'duplicate module names'
        'java-library' | 'duplicate module names'
    }

    def 'absent static runtime requirements remain optional for #javaPlugin [transitive: #transitive]'() {
        given:
        library(javaPlugin)
        descriptor(file('libs/runtime.jar'), 'fixture.runtime', ['fixture.missing'],
            Opcodes.ACC_STATIC_PHASE | (transitive ? Opcodes.ACC_TRANSITIVE : 0))
        def provided = module('provided', '1.0', 'fixture.provided')
        append('build.gradle', """
            dependencies {
                compileOnly files('${directory.toPath().relativize(provided.toPath())}')
                runtimeOnly files('libs/runtime.jar')
            }
        """)

        expect:
        run('jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().startsWith('ready\n')
        compiledDescriptor().requires().find { it.name() == 'fixture.provided' }.modifiers()*.name() == ['STATIC']
        !compiledDescriptor().requires()*.name().contains('fixture.runtime')

        where:
        javaPlugin     | transitive
        'java'         | false
        'java-library' | false
        'java'         | true
        'java-library' | true
    }

    private void library(String javaPlugin) {
        javaProject()
        file('build.gradle').text = file('build.gradle').text.replace("id 'java-library'", "id '${javaPlugin}'")
        append('build.gradle', "repositories { maven { url = uri('repo') } }\n")
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }

    private static void descriptor(File target, String name, List<String> requirements = [], int modifiers = 0,
            String packageName = 'runtime.api') {
        target.parentFile.mkdirs()
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        def module = writer.visitModule(name, 0, null)
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        requirements.each { module.visitRequire(it, modifiers, null) }
        module.visitExport(packageName.replace('.', '/'), 0)
        module.visitEnd()
        writer.visitEnd()
        def type = packageName.replace('.', '/') + '/Type'
        def classes = new ClassWriter(0)
        classes.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, type, null, 'java/lang/Object', null)
        classes.visitEnd()
        new JarOutputStream(new FileOutputStream(target)).withCloseable { jar ->
            jar.putNextEntry(new JarEntry('module-info.class'))
            jar.write(writer.toByteArray())
            jar.closeEntry()
            jar.putNextEntry(new JarEntry(type + '.class'))
            jar.write(classes.toByteArray())
            jar.closeEntry()
        }
    }

    private String report() {
        file('build/reports/java-module/main.txt').text
    }
}
