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
class ModuleWorkerToolchainSpec extends PluginFixture {
    def 'worker classes target Java 9 independently of the plugin runtime'() {
        expect:
        ['GenerateModuleDescriptor', 'GenerateModuleDescriptor$Parameters', 'ModulePathInventory',
         'ModulePathInventory$Inventory', 'ModuleRequirement', 'package-info'].every { name ->
            GenerateModuleDescriptor.getResourceAsStream(name + '.class').withCloseable { input ->
                def data = new DataInputStream(input)
                data.readInt()
                data.readUnsignedShort()
                data.readUnsignedShort() == 53
            }
        }
        GenerateModuleInfo.getResourceAsStream('GenerateModuleInfo.class').withCloseable { input ->
            def data = new DataInputStream(input)
            data.readInt()
            data.readUnsignedShort()
            data.readUnsignedShort() == 61
        }
    }

    def 'Java 11 toolchains generate compile and update descriptors targeting Java #release'() {
        given:
        library()
        module('dependency', '1.0', 'fixture.dependency')
        append('build.gradle', """
            tasks.compileJava.options.release = ${release}
            dependencies { implementation files('repo/fixture/dependency/1.0/dependency-1.0.jar') }
            java.modularity.descriptor {
                requires('java.logging')
                opens('sample')
                uses.add('java.lang.Runnable')
            }
        """)
        write('src/main/resources/META-INF/services/java.lang.Runnable', 'sample.Library\n')

        when:
        def generated = run('jar')
        def descriptor = compiledDescriptor()

        then:
        generated.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text == 'ready\ncom.example.library\n'
        descriptor.requires()*.name().containsAll(['fixture.dependency', 'java.logging'])
        descriptor.exports()*.source() == ['sample']
        descriptor.opens()*.source() == ['sample']
        descriptor.uses() == ['java.lang.Runnable'].toSet()
        descriptor.provides().find { it.service() == 'java.lang.Runnable' }.providers() == ['sample.Library']
        file('build/classes/module-info/module-info.class').withDataInputStream { input ->
            input.readInt()
            input.readUnsignedShort()
            input.readUnsignedShort() == release + 44
        }

        when:
        def replay = run('jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE

        when:
        def updated = run('updateModuleInfo')

        then:
        updated.task(':updateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('src/main/java/module-info.java').text == file('build/module-info/main/module-info.java').text

        when:
        def explicit = run('jar')

        then:
        explicit.task(':generateModuleInfo') == null
        compiledDescriptor() == descriptor

        where:
        release << [9, 11]
    }

    def 'Java 11 module discovery does not select descriptors for the Gradle runtime version'() {
        given:
        library()
        def dependency = module('dependency', '1.0', 'fixture.automatic')
        def manifest = new JarFile(dependency).withCloseable { it.manifest }
        manifest.mainAttributes.putValue('Multi-Release', 'true')
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        def module = writer.visitModule('fixture.newer', 0, null)
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        module.visitEnd()
        writer.visitEnd()
        new JarOutputStream(new FileOutputStream(dependency), manifest).withCloseable { jar ->
            jar.putNextEntry(new JarEntry('META-INF/versions/17/module-info.class'))
            jar.write(writer.toByteArray())
            jar.closeEntry()
        }
        append('build.gradle', "dependencies { implementation files('repo/fixture/dependency/1.0/dependency-1.0.jar') }\n")

        when:
        run('jar')

        then:
        file('build/reports/java-module/main.txt').text == 'ready\ncom.example.library\n'
        compiledDescriptor().requires()*.name().contains('fixture.automatic')
        !compiledDescriptor().requires()*.name().contains('fixture.newer')
    }

    private void library() {
        javaProject()
        append('build.gradle', 'java.toolchain.languageVersion = JavaLanguageVersion.of(11)\n')
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library implements Runnable { public void run() {} }
        ''')
    }
}
