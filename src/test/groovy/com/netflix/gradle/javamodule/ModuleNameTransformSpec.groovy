/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import com.sun.net.httpserver.HttpServer
import org.apache.commons.compress.archivers.zip.UnrecognizedExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipShort
import org.gradle.testkit.runner.TaskOutcome
import org.jspecify.annotations.NullMarked
import org.jspecify.annotations.Nullable

import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.Deflater
import java.util.zip.ZipEntry

@NullMarked
class ModuleNameTransformSpec extends PluginFixture {
    @Nullable HttpServer server

    def cleanup() {
        server?.stop(0)
    }

    def 'unnamed dependencies get coordinate names on compilation and runtime classpaths'() {
        given:
        library()
        def original = artifact('com.netflix.spectator', 'spectator-ext-jvm')
        def bytes = original.bytes
        repository()
        append('build.gradle', '''
            dependencies { api 'com.netflix.spectator:spectator-ext-jvm:1.0' }
            ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath'].each { name ->
                tasks.register('copy' + name.capitalize(), Copy) {
                    from configurations.named(name)
                    into layout.buildDirectory.dir('resolved/' + name)
                }
            }
        ''')

        when:
        run(':jar', ':copyCompileClasspath', ':copyRuntimeClasspath', ':copyTestCompileClasspath', ':copyTestRuntimeClasspath')

        then:
        compiledDescriptor().requires().find { it.name() == 'com.netflix.spectator.ext.jvm' }.modifiers()*.name() == ['TRANSITIVE']
        ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath'].every { name ->
            new JarFile(file("build/resolved/${name}/spectator-ext-jvm-1.0.jar")).withCloseable { jar ->
                jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == 'com.netflix.spectator.ext.jvm' &&
                    jar.getInputStream(jar.getEntry('payload.txt')).text == 'unchanged'
            }
        }
        original.bytes == bytes

        when:
        def replay = run(':jar', ':copyCompileClasspath', ':copyRuntimeClasspath', ':copyTestCompileClasspath', ':copyTestRuntimeClasspath')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':copyRuntimeClasspath').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'raw entries survive naming [duplicates: #duplicates, manifest: #hasManifest]'() {
        given:
        library()
        def original = artifact('fixture', 'raw')
        def manifest = new Manifest()
        manifest.mainAttributes.put(Attributes.Name.MANIFEST_VERSION, '1.0')
        manifest.mainAttributes.putValue('Implementation-Title', 'legacy library')
        new ZipArchiveOutputStream(original).withCloseable { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            zip.setComment('archive comment')
            if (hasManifest) {
                zip.putArchiveEntry(new ZipArchiveEntry(JarFile.MANIFEST_NAME))
                manifest.write(zip)
                zip.closeArchiveEntry()
            }
            [
                [name: 'payload.txt', method: ZipEntry.DEFLATED, text: 'first payload'],
                [name: 'stored.txt', method: ZipEntry.STORED, text: 'stored payload'],
                [name: duplicates ? 'payload.txt' : 'other.txt', method: ZipEntry.DEFLATED, text: 'second payload']
            ].eachWithIndex { value, index ->
                def entry = new ZipArchiveEntry(value.name)
                entry.method = value.method
                entry.time = 1700000000000L + index * 2000
                entry.comment = "entry ${index}"
                entry.unixMode = 0640 + index
                def extra = new UnrecognizedExtraField()
                extra.headerId = new ZipShort(0xcafe)
                extra.localFileDataData = [index, 2, 3] as byte[]
                entry.addExtraField(extra)
                zip.putArchiveEntry(entry)
                zip.write(value.text.getBytes('UTF-8'))
                zip.closeArchiveEntry()
            }
        }
        def bytes = original.bytes
        def entries = rawEntries(original)
        repository()
        append('build.gradle', """
            dependencies { api 'fixture:raw:1.0' }
            tasks.register('copyDependency', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('resolved')
            }
        """)

        when:
        run(':jar', ':copyDependency')

        then:
        compiledDescriptor().requires()*.name().contains('fixture.raw')
        def transformed = file('build/resolved/raw-1.0.jar')
        rawEntries(transformed) == entries
        new JarFile(transformed).withCloseable { jar ->
            assert jar.comment == 'archive comment'
            assert jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == 'fixture.raw'
            assert jar.manifest.mainAttributes.getValue('Implementation-Title') == (hasManifest ? 'legacy library' : null)
            assert jar.stream().filter { it.name.equalsIgnoreCase(JarFile.MANIFEST_NAME) }.count() == 1
            true
        }
        original.bytes == bytes

        when:
        def replay = run(':jar', ':copyDependency')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':copyDependency').outcome == TaskOutcome.UP_TO_DATE

        where:
        duplicates | hasManifest
        false      | true
        true       | true
        true       | false
    }

    def 'identical artifacts with different groups retain distinct coordinate names'() {
        given:
        library()
        def first = artifact('first.group', 'shared')
        artifact('second.group', 'shared').bytes = first.bytes
        repository()
        append('build.gradle', '''
            dependencies {
                implementation 'first.group:shared:1.0'
                implementation 'second.group:shared:1.0'
            }
        ''')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires()*.name().containsAll(['first.group.shared', 'second.group.shared'])
    }

    def 'the standard Maven local repository layout also supplies coordinates'() {
        given:
        library()
        def source = artifact('javax.annotation', 'jsr-275')
        def target = '.m2/repository/javax/annotation/jsr-275/1.0/jsr-275-1.0'
        write(target + '.pom', file('repo/javax/annotation/jsr-275/1.0/jsr-275-1.0.pom').text)
        file(target + '.jar').bytes = source.bytes
        append('build.gradle', '''
            repositories { maven { url = uri('.m2/repository') } }
            dependencies { api 'javax.annotation:jsr-275:1.0' }
        ''')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires()*.name().contains('javax.annotation.jsr275')
    }

    def 'existing automatic names are preserved without rewriting the artifact [signed: #signed]'() {
        given:
        library()
        def original = artifact('fixture', 'already-named', ['Automatic-Module-Name': 'existing.library'])
        if (signed) {
            sign(original, 'RSA')
        }
        repository()
        append('build.gradle', '''
            dependencies { api 'fixture:already-named:1.0' }
            tasks.register('copyDependency', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('resolved')
            }
        ''')

        expect:
        run(':jar', ':copyDependency').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires()*.name().contains('existing.library')
        file('build/resolved/already-named-1.0.jar').bytes == original.bytes
        new JarFile(file('build/resolved/already-named-1.0.jar')).withCloseable { jar ->
            def entry = jar.getJarEntry('payload.txt')
            assert jar.getInputStream(entry).withCloseable { it.text } == 'unchanged'
            assert (entry.codeSigners != null) == signed
            true
        }

        where:
        signed << [false, true]
    }

    def 'explicit descriptors from a newer compilation toolchain are preserved [multi-release: #multiRelease]'() {
        given:
        library()
        append('settings.gradle', "\ninclude 'dependency'\n")
        write('dependency/build.gradle', '''
            plugins { id 'java-library' }
            version = '1.0'
            java.toolchain.languageVersion = JavaLanguageVersion.of(21)
        ''')
        write('dependency/src/main/java/module-info.java', 'module existing.library {}')
        run(':dependency:jar')
        def original = artifact('fixture', 'explicit')
        if (multiRelease) {
            def descriptor = file('dependency/build/classes/java/main/module-info.class').bytes
            def manifest = new Manifest()
            manifest.mainAttributes.put(Attributes.Name.MANIFEST_VERSION, '1.0')
            manifest.mainAttributes.putValue('Multi-Release', 'true')
            new JarOutputStream(new FileOutputStream(original), manifest).withCloseable { jar ->
                jar.putNextEntry(new JarEntry('META-INF/versions/21/module-info.class'))
                jar.write(descriptor)
                jar.closeEntry()
            }
        } else {
            original.bytes = file('dependency/build/libs/dependency-1.0.jar').bytes
        }
        repository()
        append('build.gradle', '''
            java.toolchain.languageVersion = JavaLanguageVersion.of(21)
            dependencies { api 'fixture:explicit:1.0' }
            tasks.register('copyDependency', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('resolved')
            }
        ''')

        expect:
        run(':jar', ':copyDependency').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/generated/sources/module-info/main/module-info.java').text.contains('requires transitive existing.library;')
        file('build/resolved/explicit-1.0.jar').bytes == original.bytes

        where:
        multiRelease << [false, true]
    }

    def 'unrecognized file dependencies remain unchanged and block adoption'() {
        given:
        library()
        def original = artifact('fixture', 'unknown')
        file('unknown.jar').bytes = original.bytes
        append('build.gradle', "\ndependencies { implementation files('unknown.jar') }\n")

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains('Classpath entry is not a named module')
        !file('build/classes/java/main/module-info.class').exists()
        file('unknown.jar').bytes == original.bytes
    }

    def 'a transformed file dependency is not silently dropped from descriptor requirements'() {
        given:
        library()
        def source = artifact('fixture', 'dependency')
        def target = '.m2/repository/fixture/dependency/1.0/dependency-1.0'
        write(target + '.pom', file('repo/fixture/dependency/1.0/dependency-1.0.pom').text)
        file(target + '.jar').bytes = source.bytes
        append('build.gradle', "\ndependencies { implementation files('${target}.jar') }\n")

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains('Cannot map transformed file dependency')
        !file('build/classes/java/main/module-info.class').exists()
    }

    def 'signed dependencies are named and loadable while unrelated manifest metadata survives [#algorithm]'() {
        given:
        library()
        append('settings.gradle', "\ninclude 'dependency'\n")
        write('dependency/build.gradle', "plugins { id 'java-library' }")
        write('dependency/src/main/java/fixture/signed/Library.java', '''
            package fixture.signed;
            public class Library { public static String value() { return "signed"; } }
        ''')
        run(':dependency:jar')
        def classEntry = 'fixture/signed/Library.class'
        def original = artifact('fixture', 'signed',
            ['Implementation-Title': 'signed library', 'Signature-Version': '1.0'],
            [(classEntry): file('dependency/build/classes/java/main/' + classEntry).bytes, 'payload.txt': 'unchanged'],
            [(classEntry): ['Custom-Entry': 'retained'], 'fixture/signed/': ['Sealed': 'true'], 'unrelated/': [:]])
        sign(original, algorithm)
        def bytes = original.bytes
        def expected = new JarFile(original).withCloseable { jar ->
            def entry = jar.getJarEntry(classEntry)
            jar.getInputStream(entry).withCloseable { it.readAllBytes() }
            assert entry.codeSigners != null
            new Manifest(jar.manifest)
        }
        expected.mainAttributes.remove(Attributes.Name.SIGNATURE_VERSION)
        expected.mainAttributes.putValue('Automatic-Module-Name', 'fixture.signed')
        expected.getAttributes(classEntry).remove(new Attributes.Name('SHA-256-Digest'))
        expected.entries.remove('payload.txt')
        repository()
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library { public String value() { return fixture.signed.Library.value(); } }
        ''')
        append('build.gradle', '''
            dependencies { api 'fixture:signed:1.0' }
            tasks.register('copyDependency', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('resolved')
            }
        ''')

        when:
        def result = run(':jar', ':copyDependency', '--info')

        then:
        compiledDescriptor().requires()*.name().contains('fixture.signed')
        result.output.contains('Removed cryptographic signature file')
        def transformed = file('build/resolved/signed-1.0.jar')
        new JarFile(transformed).withCloseable { jar ->
            assert jar.manifest == expected
            assert jar.getJarEntry('META-INF/SIGNER.SF') == null
            assert jar.getJarEntry('META-INF/SIGNER.' + algorithm) == null
            assert jar.getInputStream(jar.getJarEntry('payload.txt')).withCloseable { it.text } == 'unchanged'
            true
        }
        new URLClassLoader([transformed.toURI().toURL()] as URL[], (ClassLoader) null).withCloseable { loader ->
            def type = loader.loadClass('fixture.signed.Library')
            assert type.getMethod('value').invoke(null) == 'signed'
            assert type.signers == null
            true
        }
        original.bytes == bytes

        when:
        def replay = run(':jar', ':copyDependency')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':copyDependency').outcome == TaskOutcome.UP_TO_DATE

        where:
        algorithm << ['RSA', 'DSA', 'EC']
    }

    def 'signature cleanup distinguishes signing files from similarly named resources'() {
        given:
        library()
        def original = artifact('fixture', 'signature-files', [:], [
            'META-INF/EXAMPLE.sF': 'signature',
            'META-INF/EXAMPLE.rsa': 'signature',
            'META-INF/EXAMPLE.DsA': 'signature',
            'META-INF/EXAMPLE.eC': 'signature',
            'META-INF/SIG-CUSTOM': 'signature',
            'META-INF/nested/EXAMPLE.SF': 'retained nested resource',
            'example.RSA': 'retained ordinary resource'
        ])
        def bytes = original.bytes
        repository()
        append('build.gradle', '''
            dependencies { api 'fixture:signature-files:1.0' }
            tasks.register('copyDependency', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('resolved')
            }
        ''')

        when:
        run(':jar', ':copyDependency')

        then:
        compiledDescriptor().requires()*.name().contains('fixture.signature.files')
        new JarFile(file('build/resolved/signature-files-1.0.jar')).withCloseable { jar ->
            assert jar.stream().map { it.name }.toList() == [
                JarFile.MANIFEST_NAME, 'META-INF/nested/EXAMPLE.SF', 'example.RSA'
            ]
            assert jar.getInputStream(jar.getJarEntry('META-INF/nested/EXAMPLE.SF'))
                .withCloseable { it.text } == 'retained nested resource'
            assert jar.getInputStream(jar.getJarEntry('example.RSA'))
                .withCloseable { it.text } == 'retained ordinary resource'
            true
        }
        original.bytes == bytes
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }

    private File artifact(String group, String name, Map<String, String> attributes = [:],
                          Map<String, ?> entries = ['payload.txt': 'unchanged'],
                          Map<String, Map<String, String>> sections = [:]) {
        def base = "repo/${group.replace('.', '/')}/${name}/1.0/${name}-1.0"
        write(base + '.pom', """
            <project><modelVersion>4.0.0</modelVersion><groupId>${group}</groupId>
            <artifactId>${name}</artifactId><version>1.0</version></project>
        """)
        def manifest = new Manifest()
        manifest.mainAttributes.put(Attributes.Name.MANIFEST_VERSION, '1.0')
        attributes.each { key, value -> manifest.mainAttributes.putValue(key, value) }
        sections.each { sectionName, values ->
            def section = new Attributes()
            values.each { key, value -> section.putValue(key, value) }
            manifest.entries.put(sectionName, section)
        }
        def target = file(base + '.jar')
        new JarOutputStream(new FileOutputStream(target), manifest).withCloseable { jar ->
            entries.each { name_, content ->
                def entry = new JarEntry(name_)
                entry.time = 0
                jar.putNextEntry(entry)
                jar.write(content instanceof byte[] ? content : content.toString().getBytes('UTF-8'))
                jar.closeEntry()
            }
        }
        target
    }

    private void sign(File artifact, String algorithm) {
        def keystore = file('signer.p12').absolutePath
        tool('keytool', '-genkeypair', '-alias', 'signer', '-keystore', keystore,
            '-storetype', 'PKCS12', '-storepass', 'changeit', '-keypass', 'changeit',
            '-keyalg', algorithm, '-keysize', algorithm == 'EC' ? '256' : '2048',
            '-dname', 'CN=Module transform test', '-validity', '1', '-noprompt')
        tool('jarsigner', '-keystore', keystore, '-storepass', 'changeit', '-keypass', 'changeit',
            '-digestalg', 'SHA-256', artifact.absolutePath, 'signer')
    }

    private static void tool(String name, String... arguments) {
        def executable = new File(System.getProperty('java.home'), 'bin/' + name).absolutePath
        def process = new ProcessBuilder([executable] + arguments.toList()).redirectErrorStream(true).start()
        def output = process.inputStream.text
        assert process.waitFor() == 0: output
    }

    private static List<Map<String, Object>> rawEntries(File artifact) {
        ZipFile.builder().setFile(artifact).get().withCloseable { zip ->
            zip.entriesInPhysicalOrder.findAll { !it.name.equalsIgnoreCase(JarFile.MANIFEST_NAME) }.collect { entry ->
                [
                    name: entry.name,
                    method: entry.method,
                    size: entry.size,
                    compressedSize: entry.compressedSize,
                    crc: entry.crc,
                    time: entry.time,
                    comment: entry.comment,
                    unixMode: entry.unixMode,
                    extra: entry.getExtraField(new ZipShort(0xcafe)).localFileDataData.toList(),
                    payload: zip.getRawInputStream(entry).withCloseable { it.bytes.toList() }
                ]
            }
        }
    }

    private void repository() {
        def root = file('repo').toPath()
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/') { exchange ->
            def target = root.resolve(exchange.requestURI.path.substring(1)).normalize()
            if (target.startsWith(root) && target.toFile().isFile()) {
                def bytes = target.toFile().bytes
                exchange.sendResponseHeaders(200, exchange.requestMethod == 'HEAD' ? -1 : bytes.length)
                if (exchange.requestMethod != 'HEAD') {
                    exchange.responseBody.write(bytes)
                }
            } else {
                exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        server.start()
        append('build.gradle', """
            repositories { maven { url = uri('http://127.0.0.1:${server.address.port}'); allowInsecureProtocol = true } }
        """)
    }
}
