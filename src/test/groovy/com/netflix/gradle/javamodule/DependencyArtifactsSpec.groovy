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

import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

@NullMarked
class DependencyArtifactsSpec extends PluginFixture {
    def 'dependencies retain their bytes and module identities on all classpaths [named: #named, signed: #signed]'() {
        given:
        library()
        def original = module('dependency', '1.0', 'existing.library')
        if (!named) {
            new JarOutputStream(new FileOutputStream(original)).withCloseable { jar ->
                jar.putNextEntry(new JarEntry('payload.txt'))
                jar.write('unchanged'.bytes)
                jar.closeEntry()
            }
        }
        if (signed) {
            sign(original)
        }
        def bytes = original.bytes
        append('build.gradle', '''
            repositories { maven { url = uri('repo') } }
            dependencies { api 'fixture:dependency:1.0' }
            ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath'].each { name ->
                tasks.register('copy' + name.capitalize(), Copy) {
                    from configurations.named(name)
                    into layout.buildDirectory.dir('resolved/' + name)
                }
            }
        ''')
        def tasks = ['jar', 'copyCompileClasspath', 'copyRuntimeClasspath', 'copyTestCompileClasspath', 'copyTestRuntimeClasspath']

        when:
        run(*tasks)

        then:
        compiledDescriptor().requires()*.name().contains('existing.library') == named
        ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath'].each { name ->
            assert file("build/resolved/${name}/dependency-1.0.jar").bytes == bytes
        }
        original.bytes == bytes
        if (signed) {
            new JarFile(file('build/resolved/runtimeClasspath/dependency-1.0.jar')).withCloseable { jar ->
                def entry = jar.getJarEntry(named ? 'version.txt' : 'payload.txt')
                jar.getInputStream(entry).withCloseable { it.readAllBytes() }
                assert entry.codeSigners != null
            }
        }

        when:
        def replay = run(*tasks)

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':copyRuntimeClasspath').outcome == TaskOutcome.UP_TO_DATE

        where:
        named | signed
        false | false
        false | true
        true  | false
        true  | true
    }

    def 'explicit descriptors from a newer compilation toolchain are preserved [multi-release: #multiRelease, rule: #operation]'() {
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
        def original = module('explicit', '1.0', 'unused.name')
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
        append('build.gradle', '''
            java.toolchain.languageVersion = JavaLanguageVersion.of(21)
            repositories { maven { url = uri('repo') } }
            dependencies { api 'fixture:explicit:1.0' }
            tasks.register('copyDependency', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('resolved')
            }
        ''')

        append('build.gradle', """
            dependencies.components.withModule('fixture:explicit', com.netflix.gradle.javamodule.AutomaticModuleNameRule.${operation}) {
                params('1.+')
            }
        """)

        expect:
        run(':jar', ':copyDependency').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/generated/sources/module-info/main/module-info.java').text.contains('requires transitive existing.library;')
        file('build/resolved/explicit-1.0.jar').bytes == original.bytes

        where:
        multiRelease | operation
        false        | 'Add'
        false        | 'Strip'
        true         | 'Add'
        true         | 'Strip'
    }

    def 'unnamed file and directory dependencies do not prevent generation'() {
        given:
        library()
        def original = file('not-a-module!.jar')
        new JarOutputStream(new FileOutputStream(original)).close()
        file('legacy-classes').mkdirs()
        append('build.gradle', "\ndependencies { implementation files('not-a-module!.jar', 'legacy-classes') }\n")

        expect:
        run('jar').task(':compileModuleInfo').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires()*.name() == ['java.base']
        run('jar').output.contains('Configuration cache entry reused')
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }

    private void sign(File artifact) {
        def keystore = file('signer.p12').absolutePath
        tool('keytool', '-genkeypair', '-alias', 'signer', '-keystore', keystore,
            '-storetype', 'PKCS12', '-storepass', 'changeit', '-keypass', 'changeit',
            '-keyalg', 'RSA', '-keysize', '2048', '-dname', 'CN=Dependency test', '-validity', '1', '-noprompt')
        tool('jarsigner', '-keystore', keystore, '-storepass', 'changeit', '-keypass', 'changeit',
            '-digestalg', 'SHA-256', artifact.absolutePath, 'signer')
    }

    private static void tool(String name, String... arguments) {
        def executable = new File(System.getProperty('java.home'), 'bin/' + name).absolutePath
        def process = new ProcessBuilder([executable] + arguments.toList()).redirectErrorStream(true).start()
        def output = process.inputStream.text
        assert process.waitFor() == 0: output
    }
}
