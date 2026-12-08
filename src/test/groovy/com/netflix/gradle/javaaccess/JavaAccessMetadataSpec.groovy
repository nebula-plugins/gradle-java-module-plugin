/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javaaccess

import org.jspecify.annotations.NullMarked
import spock.lang.Specification
import spock.lang.TempDir

import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

@NullMarked
class JavaAccessMetadataSpec extends Specification {
    @TempDir File directory

    def 'properties and arguments use the same four access capabilities'() {
        given:
        def resource = new File(directory, JavaAccessMetadata.RESOURCE)
        resource.parentFile.mkdirs()
        resource.text = '''
            add-exports=java.base/jdk.internal.misc=example.library
            add-opens=java.base/java.lang=example.library java.base/java.lang=example.other
            enable-native-access=example.second example.first
            enable-final-field-mutation=example.library
        '''.stripIndent()
        def arguments = [
            '--unrelated=ignored',
            '--add-exports', 'java.base/jdk.internal.misc=example.library',
            '--add-opens=java.base/java.lang=example.other,example.library',
            '--enable-native-access=example.first,example.second',
            '--enable-final-field-mutation', 'example.library'
        ]

        expect:
        JavaAccessMetadata.read(directory).arguments(true) == JavaAccessMetadata.parseArguments(arguments).arguments(true)
        JavaAccessMetadata.read(directory).arguments(false) == ['--add-exports=java.base/jdk.internal.misc=example.library']
    }

    def 'jar and directory metadata merge deterministically without duplicate grants'() {
        given:
        def resource = new File(directory, JavaAccessMetadata.RESOURCE)
        resource.parentFile.mkdirs()
        resource.text = 'add-opens=java.base/java.util=example.library\n'
        def archive = new File(directory, 'library.jar')
        new JarOutputStream(new FileOutputStream(archive)).withCloseable { jar ->
            jar.putNextEntry(new JarEntry(JavaAccessMetadata.RESOURCE))
            jar.write('add-opens=java.base/java.lang=example.library java.base/java.util=example.library\n'.bytes)
            jar.closeEntry()
        }

        when:
        def access = JavaAccessMetadata.read(directory)
        access.add(JavaAccessMetadata.read(archive))

        then:
        access.arguments(true) == [
            '--add-opens=java.base/java.lang=example.library',
            '--add-opens=java.base/java.util=example.library'
        ]
    }

    def 'missing grants are reported together and unnamed access is not a named module grant'() {
        given:
        def required = JavaAccessMetadata.parseArguments([
            '--add-exports=java.base/jdk.internal.misc=example.library',
            '--add-opens=java.base/java.lang=example.library',
            '--enable-native-access=example.library',
            '--enable-final-field-mutation=example.library'
        ])
        def granted = JavaAccessMetadata.parseArguments([
            '--add-exports=java.base/jdk.internal.misc=example.library',
            '--add-opens=java.base/java.lang=ALL-UNNAMED',
            '--enable-native-access=ALL-UNNAMED'
        ])

        expect:
        required.missingFrom(granted, ['example.library'].toSet()) == [
            '--add-opens=java.base/java.lang=example.library',
            '--enable-native-access=example.library',
            '--enable-final-field-mutation=example.library'
        ]
        required.missingFrom(required, ['example.library'].toSet()).empty
        JavaAccessMetadata.parseArguments(['--add-opens=java.base/java.lang=ALL-UNNAMED'])
            .missingFrom(new JavaAccessMetadata(), ['example.library'].toSet()).empty
    }

    def 'requirements are limited to recipients on the consuming module path'() {
        given:
        def required = JavaAccessMetadata.parseArguments([
            '--add-exports=java.base/jdk.internal.misc=example.library,example.absent',
            '--add-opens=java.base/java.lang=example.library,example.absent',
            '--enable-native-access=example.library,example.absent,ALL-UNNAMED',
            '--enable-final-field-mutation=example.library,example.absent'
        ])

        expect:
        required.missingFrom(new JavaAccessMetadata(), ['example.library'].toSet()) == [
            '--add-exports=java.base/jdk.internal.misc=example.library',
            '--add-opens=java.base/java.lang=example.library',
            '--enable-native-access=example.library',
            '--enable-final-field-mutation=example.library'
        ]
        required.missingFrom(new JavaAccessMetadata(), [].toSet()).empty
        required.missingFrom(required, ['example.library'].toSet()).empty
    }

    def 'missing resources are empty but malformed metadata fails'() {
        expect:
        JavaAccessMetadata.read(directory).arguments(true).empty
        JavaAccessMetadata.read(new File(directory, 'absent.jar')).arguments(true).empty

        when:
        def resource = new File(directory, JavaAccessMetadata.RESOURCE)
        resource.parentFile.mkdirs()
        resource.text = 'unknown-capability=example.library\n'
        JavaAccessMetadata.read(directory)

        then:
        def exception = thrown(IllegalArgumentException)
        exception.message.contains('unknown-capability')
    }

    def 'invalid recognized argument fails rather than being silently ignored'() {
        when:
        JavaAccessMetadata.parseArguments(arguments)

        then:
        thrown(IllegalArgumentException)

        where:
        arguments << [
            ['--add-opens'],
            ['--add-opens=java.base/java.lang'],
            ['--add-opens=java.base/java.lang='],
            ['--add-opens=java.base/java.lang=not-a-module'],
            ['--enable-native-access=example.library,'],
            ['--enable-final-field-mutation=']
        ]
    }
}
