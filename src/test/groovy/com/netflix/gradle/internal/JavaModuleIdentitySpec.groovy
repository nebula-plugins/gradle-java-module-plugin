/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.internal

import org.jspecify.annotations.NullMarked
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import spock.lang.Specification
import spock.lang.TempDir

import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

@NullMarked
class JavaModuleIdentitySpec extends Specification {
    @TempDir File directory

    def 'descriptor identities do not depend on the Gradle daemon class file version'() {
        given:
        new File(directory, 'module-info.class').bytes = descriptor('example.future', Opcodes.V25)

        expect:
        JavaModuleIdentity.read(directory, 25) == 'example.future'
    }

    def 'explicit descriptors take precedence over automatic module names'() {
        given:
        def jar = archive('library.jar', ['Automatic-Module-Name': 'example.automatic'],
            ['module-info.class': descriptor('example.explicit', Opcodes.V17)])

        expect:
        JavaModuleIdentity.read(jar, 17) == 'example.explicit'
    }

    def 'multi release descriptor selection follows the consuming Java version'() {
        given:
        def jar = archive('library.jar', ['Automatic-Module-Name': 'example.automatic', 'Multi-Release': 'true'],
            ['META-INF/versions/25/module-info.class': descriptor('example.explicit', Opcodes.V25)])

        expect:
        JavaModuleIdentity.read(jar, 17) == 'example.automatic'
        JavaModuleIdentity.read(jar, 25) == 'example.explicit'
    }

    def 'versioned descriptors without the multi release header are ignored'() {
        given:
        def jar = archive('library.jar', ['Automatic-Module-Name': 'example.automatic'],
            ['META-INF/versions/9/module-info.class': descriptor('example.ignored', Opcodes.V9)])

        expect:
        JavaModuleIdentity.read(jar, 25) == 'example.automatic'
    }

    def 'future only multi release descriptors can leave a filename derived automatic module'() {
        given:
        def jar = archive('future-library-1.2.jar', ['Multi-Release': 'true'],
            ['META-INF/versions/25/module-info.class': descriptor('example.explicit', Opcodes.V25)])

        expect:
        JavaModuleIdentity.read(jar, 17) == 'future.library'
    }

    private File archive(String name, Map<String, String> attributes, Map<String, byte[]> entries) {
        def jar = new File(directory, name)
        def manifest = new Manifest()
        manifest.mainAttributes.put(Attributes.Name.MANIFEST_VERSION, '1.0')
        attributes.each { key, value -> manifest.mainAttributes.putValue(key, value) }
        new JarOutputStream(new FileOutputStream(jar), manifest).withCloseable { output ->
            entries.each { path, bytes ->
                output.putNextEntry(new JarEntry(path))
                output.write(bytes)
                output.closeEntry()
            }
        }
        jar
    }

    private static byte[] descriptor(String name, int version) {
        def writer = new ClassWriter(0)
        writer.visit(version, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        writer.visitModule(name, 0, null).visitEnd()
        writer.visitEnd()
        writer.toByteArray()
    }
}
