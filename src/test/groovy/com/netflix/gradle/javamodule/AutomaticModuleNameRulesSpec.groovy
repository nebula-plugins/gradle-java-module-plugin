/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jspecify.annotations.NullMarked
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

import java.lang.module.ModuleFinder
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.Manifest

@NullMarked
class AutomaticModuleNameRulesSpec extends PluginFixture {
    private static final List<String> CLASSPATHS = ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath']

    def 'version-scoped #operation corrections apply on every classpath for #version'() {
        given:
        library()
        def original = artifact('legacy-api', version, operation == 'Strip')
        def bytes = original.bytes
        correction('legacy-api', operation, '[1.0,2.0)', version)
        copies()

        when:
        run('jar', 'copyDependencies')

        then:
        def selected = version == '1.5'
        def expected = operation == 'Add' ? (selected ? 'legacy.api' : null) : (selected ? null : 'original.name')
        CLASSPATHS.each { name ->
            def resolved = file("build/resolved/${name}/legacy-api-${version}.jar")
            new JarFile(resolved).withCloseable { jar ->
                assert jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == expected
            }
            if (!selected) {
                assert resolved.bytes == bytes
            }
        }
        compiledDescriptor().requires()*.name().contains(expected) == (expected != null)
        original.bytes == bytes

        when:
        def replay = run('jar', 'copyDependencies')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':copyDependencies').outcome == TaskOutcome.UP_TO_DATE

        where:
        operation | version
        'Add'     | '1.5'
        'Add'     | '2.0'
        'Strip'   | '1.5'
        'Strip'   | '2.0'
    }

    def '#operation leaves jars unchanged when the requested manifest state already exists'() {
        given:
        library()
        def original = artifact('legacy-api', '1.0', named)
        def bytes = original.bytes
        correction('legacy-api', operation, '1.0')
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        CLASSPATHS.each { name ->
            assert file("build/resolved/${name}/legacy-api-1.0.jar").bytes == bytes
        }

        where:
        operation | named
        'Add'     | true
        'Strip'   | false
    }

    def 'corrections apply to Gradle module metadata variants'() {
        given:
        library()
        artifact('legacy-api', '1.0', false)
        def pom = file('repo/fixture/legacy-api/1.0/legacy-api-1.0.pom')
        pom.text = pom.text.replace('</project>', '<!-- do_not_remove: published-with-gradle-metadata --></project>')
        write('repo/fixture/legacy-api/1.0/legacy-api-1.0.module', '''
            {
                "formatVersion": "1.1",
                "component": { "group": "fixture", "module": "legacy-api", "version": "1.0" },
                "variants": [
                    {
                        "name": "apiElements",
                        "attributes": { "org.gradle.usage": "java-api", "org.gradle.category": "library", "org.gradle.libraryelements": "jar" },
                        "files": [{ "name": "legacy-api-1.0.jar", "url": "legacy-api-1.0.jar" }]
                    },
                    {
                        "name": "runtimeElements",
                        "attributes": { "org.gradle.usage": "java-runtime", "org.gradle.category": "library", "org.gradle.libraryelements": "jar" },
                        "files": [{ "name": "legacy-api-1.0.jar", "url": "legacy-api-1.0.jar" }]
                    }
                ]
            }
        ''')
        correction('legacy-api', 'Add', '1.0')
        copies()

        expect:
        run('jar', 'copyDependencies').task(':compileModuleInfo').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires()*.name().contains('legacy.api')
        CLASSPATHS.each { name ->
            new JarFile(file("build/resolved/${name}/legacy-api-1.0.jar")).withCloseable { jar ->
                assert jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == 'legacy.api'
            }
        }
    }

    def 'stripping names allows split automatic modules to remain on the classpath'() {
        given:
        library()
        artifact('first', '1.0', true, 'shared/First', false, 'first.module')
        artifact('second', '1.0', true, 'shared/Second', false, 'second.module')
        correction('first', 'Strip', '1.+')
        correction('second', 'Strip', '1.+')
        append('build.gradle', '''
            apply plugin: 'application'
            application { mainClass = 'sample.Library' }
        ''')
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library {
                public static void main(String[] args) {
                    if (!Library.class.getModule().isNamed()
                            || shared.First.class.getModule().isNamed()
                            || shared.Second.class.getModule().isNamed()) {
                        throw new AssertionError("Incorrect module/classpath split");
                    }
                    System.out.println("Split dependencies remain accessible");
                }
            }
        ''')

        expect:
        run('run', 'startScripts').output.contains('Split dependencies remain accessible')
        compiledDescriptor().requires()*.name() == ['java.base']
        file('build/reports/java-module/main.txt').text.startsWith('ready\n')
    }

    def '#operation preserves archive entries and manifest sections while removing invalidated signatures'() {
        given:
        library()
        def original = artifact('legacy-api', '1.0', operation == 'Strip', 'legacy/Api', true)
        correction('legacy-api', operation, '1.0')
        copies()

        when:
        run('copyDependencies')

        then:
        def resolved = file('build/resolved/runtimeClasspath/legacy-api-1.0.jar')
        new JarFile(resolved).withCloseable { jar ->
            assert jar.manifest.mainAttributes.getValue('X-Retained') == 'main'
            assert jar.manifest.getAttributes('payload.txt').getValue('X-Retained') == 'section'
            assert jar.manifest.getAttributes('payload.txt').getValue('SHA-256-Digest') == null
            assert jar.manifest.mainAttributes.getValue('Signature-Version') == null
            assert jar.getJarEntry('META-INF/SIGNER.SF') == null
            assert jar.getJarEntry('META-INF/SIGNER.RSA') == null
            assert jar.getInputStream(jar.getJarEntry('META-INF/services/legacy.Service')).text == 'legacy.Api\n'
            assert jar.comment == 'original archive'
            true
        }
        ZipFile.builder().setFile(resolved).get().withCloseable { zip ->
            def entries = zip.getEntries('payload.txt').toList()
            assert entries.size() == 2
            assert entries.collect { zip.getInputStream(it).text } == ['first', 'second']
            assert entries.every { it.unixMode == 33188 && it.time == 1000000000000L }
            true
        }
        new JarFile(original, false).withCloseable { jar ->
            assert jar.getJarEntry('META-INF/SIGNER.SF') != null
            true
        }

        where:
        operation << ['Add', 'Strip']
    }

    def '#operation rewrites signed jars without altering payload bytes'() {
        given:
        library()
        def original = artifact('legacy-api', '1.0', operation == 'Strip')
        def keystore = file('signer.p12').absolutePath
        tool('keytool', '-genkeypair', '-alias', 'signer', '-keystore', keystore,
            '-storetype', 'PKCS12', '-storepass', 'changeit', '-keypass', 'changeit',
            '-keyalg', 'RSA', '-keysize', '2048', '-dname', 'CN=Module name test', '-validity', '1', '-noprompt')
        tool('jarsigner', '-keystore', keystore, '-storepass', 'changeit', '-keypass', 'changeit',
            '-digestalg', 'SHA-256', original.absolutePath, 'signer')
        def bytes = original.bytes
        correction('legacy-api', operation, '1.0')
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        original.bytes == bytes
        new JarFile(file('build/resolved/runtimeClasspath/legacy-api-1.0.jar')).withCloseable { jar ->
            assert jar.getInputStream(jar.getJarEntry('payload.txt')).text == 'first'
            assert jar.getJarEntry('payload.txt').codeSigners == null
            assert jar.stream().noneMatch { it.name.endsWith('.SF') || it.name.endsWith('.RSA') }
            true
        }

        where:
        operation << ['Add', 'Strip']
    }

    def 'name corrections preserve downstream artifact transforms'() {
        given:
        library()
        artifact('legacy-api', '1.0', false)
        correction('legacy-api', 'Add', '1.0')
        append('build.gradle', '''
            import org.gradle.api.artifacts.transform.*
            import org.gradle.api.artifacts.type.ArtifactTypeDefinition
            import java.util.jar.JarFile

            @CacheableTransform
            abstract class VerifyModuleName implements TransformAction<TransformParameters.None> {
                @InputArtifact
                @PathSensitive(PathSensitivity.NAME_ONLY)
                abstract Provider<FileSystemLocation> getInputArtifact()

                void transform(TransformOutputs outputs) {
                    new JarFile(inputArtifact.get().asFile).withCloseable { jar ->
                        def name = jar.manifest.mainAttributes.getValue('Automatic-Module-Name')
                        assert name == 'legacy.api'
                        outputs.file('verified.txt').text = name
                    }
                }
            }
            dependencies.registerTransform(VerifyModuleName) {
                from.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'jar')
                to.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'verified-module-name')
            }
            def verified = configurations.runtimeClasspath.incoming.artifactView {
                attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'verified-module-name')
            }.files
            tasks.register('copyVerified', Copy) {
                from verified
                into layout.buildDirectory.dir('verified')
            }
        ''')

        expect:
        run('copyVerified').task(':copyVerified').outcome == TaskOutcome.SUCCESS
        file('build/verified/verified.txt').text == 'legacy.api'
        !file('build/verified/legacy-api-1.0.jar').exists()
        run('copyVerified').output.contains('Configuration cache entry reused')
    }

    def 'implicit names participate in transform caching even when the contents are identical'() {
        given:
        library()
        def first = artifact('first-api', '1.0', false)
        def second = artifact('second-api', '1.0', false)
        assert first.bytes == second.bytes
        correction('first-api', 'Add', '1.0')
        correction('second-api', 'Add', '1.0')
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        ['first', 'second'].each { name ->
            new JarFile(file("build/resolved/runtimeClasspath/${name}-api-1.0.jar")).withCloseable { jar ->
                assert jar.manifest.mainAttributes.getValue('Automatic-Module-Name') == "${name}.api"
            }
        }
    }

    def 'rules are usable from Kotlin DSL and preserve unrelated dependencies'() {
        given:
        library()
        def original = artifact('legacy-api', '1.0', false)
        def untouched = artifact('untouched', '1.0', true)
        artifact('split', '1.0', true)
        file('build.gradle').delete()
        write('build.gradle.kts', '''
            plugins {
                `java-library`
                id("com.netflix.nebula.java-module")
            }
            group = "com.example"
            repositories { maven { url = uri("repo") } }
            dependencies {
                api("fixture:legacy-api:1.0")
                api("fixture:untouched:1.0")
                api("fixture:split:1.0")
            }
            java {
                modularity {
                    automaticModuleNames {
                        add("fixture:legacy-api:1.+")
                        strip("fixture:split:[1.0,2.0)")
                    }
                }
            }
            tasks.register<Copy>("copyDependencies") {
                from(configurations.runtimeClasspath)
                into(layout.buildDirectory.dir("resolved"))
            }
        ''')

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        ModuleFinder.of(file('build/resolved/legacy-api-1.0.jar').toPath()).findAll().first().descriptor().name() == 'legacy.api'
        file('build/resolved/untouched-1.0.jar').bytes == untouched.bytes
        new JarFile(file('build/resolved/split-1.0.jar')).withCloseable {
            it.manifest.mainAttributes.getValue('Automatic-Module-Name') == null
        }
        run('copyDependencies').output.contains('Configuration cache entry reused')
        new JarFile(original).withCloseable { it.manifest.mainAttributes.getValue('Automatic-Module-Name') == null }
    }

    def 'corrections reject notation that cannot select a versioned module [notation: #notation]'() {
        given:
        library()
        append('build.gradle', "java.modularity.automaticModuleNames.add('${notation}')\n")

        expect:
        GradleRunner.create().withProjectDir(directory).withPluginClasspath()
            .withArguments('help', '--no-watch-fs', '--max-workers=2',
                "-Dorg.gradle.java.home=${System.getProperty('java.home')}".toString())
            .buildAndFail().output.contains('Expected group:name:version without a classifier or extension')

        where:
        notation << ['fixture:legacy-api', 'fixture:legacy-api:1.0:linux', 'fixture:legacy-api:1.0@jar']
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        append('build.gradle', "\nrepositories { maven { url = uri('repo') } }\n")
    }

    private void correction(String name, String operation, String versions, String version = '1.0') {
        append('build.gradle', """
            dependencies {
                api 'fixture:${name}:${version}'
            }
            java.modularity.automaticModuleNames {
                ${operation.toLowerCase(Locale.ROOT)}('fixture:${name}:${versions}')
            }
        """)
    }

    private void copies() {
        append('build.gradle', '''
            tasks.register('copyDependencies', Copy) {
                ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath'].each { name ->
                    into(name) { from configurations.named(name) }
                }
                into layout.buildDirectory.dir('resolved')
            }
            tasks.register('unused', JavaExec) { throw new GradleException('unused task realized') }
        ''')
    }

    private File artifact(String name, String version, boolean named, String type = 'legacy/Api', boolean duplicates = false,
                          String moduleName = 'original.name') {
        def target = module(name, version, 'original.name')
        def manifest = new Manifest()
        manifest.mainAttributes.put(Attributes.Name.MANIFEST_VERSION, '1.0')
        manifest.mainAttributes.putValue('X-Retained', 'main')
        if (named) {
            manifest.mainAttributes.putValue('Automatic-Module-Name', moduleName)
        }
        if (duplicates) {
            manifest.mainAttributes.putValue('Signature-Version', '1.0')
            def section = new Attributes()
            section.putValue('X-Retained', 'section')
            section.putValue('SHA-256-Digest', 'obsolete')
            manifest.entries.put('payload.txt', section)
        }
        def bytes = new ByteArrayOutputStream()
        manifest.write(bytes)
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, type, null, 'java/lang/Object', null)
        writer.visitEnd()
        new ZipArchiveOutputStream(target).withCloseable { zip ->
            zip.setComment('original archive')
            entry(zip, JarFile.MANIFEST_NAME, bytes.toByteArray())
            entry(zip, type + '.class', writer.toByteArray())
            entry(zip, 'payload.txt', 'first'.bytes)
            if (duplicates) {
                entry(zip, 'payload.txt', 'second'.bytes)
                entry(zip, 'META-INF/SIGNER.SF', 'signature'.bytes)
                entry(zip, 'META-INF/SIGNER.RSA', 'signature'.bytes)
                entry(zip, 'META-INF/services/legacy.Service', 'legacy.Api\n'.bytes)
            }
        }
        target
    }

    private static void tool(String name, String... arguments) {
        def executable = new File(System.getProperty('java.home'), 'bin/' + name).absolutePath
        def process = new ProcessBuilder([executable] + arguments.toList()).redirectErrorStream(true).start()
        def output = process.inputStream.text
        assert process.waitFor() == 0: output
    }

    private static void entry(ZipArchiveOutputStream zip, String name, byte[] content) {
        def entry = new ZipArchiveEntry(name)
        entry.time = 1000000000000L
        entry.unixMode = 33188
        zip.putArchiveEntry(entry)
        zip.write(content)
        zip.closeArchiveEntry()
    }
}
