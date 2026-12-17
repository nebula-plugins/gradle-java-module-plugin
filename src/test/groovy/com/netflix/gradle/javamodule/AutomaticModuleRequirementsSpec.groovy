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

import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

@NullMarked
class AutomaticModuleRequirementsSpec extends PluginFixture {
    private static final List<String> CLASSPATHS = ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath']

    def 'explicit requirements name implicit dependencies without changing unrelated artifacts'() {
        given:
        library()
        def legacy = artifact('legacy-api', 'legacy/Api')
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['legacy.api']))
        def untouched = artifact('9invalid', 'unused/Api')
        dependsOnLegacy(consumer)
        def original = legacy.bytes
        def explicit = consumer.bytes
        append('build.gradle', '''
            dependencies {
                api 'fixture:consumer:1.0'
                implementation 'fixture:9invalid:1.0'
            }
        ''')
        copies()

        when:
        run('jar', 'copyDependencies')

        then:
        CLASSPATHS.each { name ->
            assert automaticName("build/resolved/${name}/legacy-api-1.0.jar") == 'legacy.api'
            assert file("build/resolved/${name}/consumer-1.0.jar").bytes == explicit
            assert file("build/resolved/${name}/9invalid-1.0.jar").bytes == untouched.bytes
        }
        compiledDescriptor().requires()*.name().contains('consumer')
        legacy.bytes == original

        when:
        def replay = run('jar', 'copyDependencies')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':copyDependencies').outcome == TaskOutcome.UP_TO_DATE
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'inference can be disabled without changing dependency jars'() {
        given:
        library()
        def legacy = artifact('legacy-api', 'legacy/Api')
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['legacy.api']))
        dependsOnLegacy(consumer)
        append('build.gradle', '''
            java.modularity.inferModulePath = false
            dependencies { api 'fixture:consumer:1.0' }
        ''')
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        CLASSPATHS.each { name ->
            assert file("build/resolved/${name}/legacy-api-1.0.jar").bytes == legacy.bytes
        }
    }

    def 'strip rules veto inferred names [previously named: #named]'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api', null, named ? 'legacy.api' : null)
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['legacy.api']))
        dependsOnLegacy(consumer)
        append('build.gradle', '''
            dependencies {
                api 'fixture:consumer:1.0'
            }
            java.modularity.automaticModuleNames.strip('fixture:legacy-api:1.+')
        ''')
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        CLASSPATHS.each { name ->
            assert automaticName("build/resolved/${name}/legacy-api-1.0.jar") == null
        }

        where:
        named << [false, true]
    }

    def 'runtime naming retains compile requirements without depending on project compilation'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api')
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['legacy.api']))
        dependsOnLegacy(consumer)
        append('build.gradle', '''
            apply plugin: 'application'
            dependencies {
                compileOnly 'fixture:consumer:1.0'
                implementation 'fixture:legacy-api:1.0'
            }
            application { mainClass = 'sample.Library' }
            abstract class GenerateRuntimeSource extends DefaultTask {
                @Classpath abstract ConfigurableFileCollection getLibraries()
                @OutputDirectory abstract DirectoryProperty getDestinationDirectory()
                @TaskAction void generate() {
                    def target = destinationDirectory.file('generated/RuntimeModel.java').get().asFile
                    target.parentFile.mkdirs()
                    target.text = 'package generated; public class RuntimeModel { public static final int COUNT = ' + libraries.files.size() + '; }'
                }
            }
            def generateRuntimeSource = tasks.register('generateRuntimeSource', GenerateRuntimeSource) {
                libraries.from(configurations.runtimeClasspath)
                destinationDirectory = layout.buildDirectory.dir('generated/runtime-source')
            }
            sourceSets.main.java.srcDir(generateRuntimeSource.flatMap { it.destinationDirectory })
            tasks.register('copyRuntime', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('runtime-copy')
            }
        ''')
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library {
                public static void main(String[] args) {
                    if (!Library.class.getModule().isNamed() || !legacy.Api.class.getModule().isNamed()) {
                        throw new AssertionError("Module names were lost at runtime");
                    }
                    System.out.println("Runtime names retained");
                }
            }
        ''')

        when:
        def copy = run('copyRuntime')

        then:
        copy.task(':compileJava') == null
        copy.task(':generateModuleInfo') == null
        automaticName('build/runtime-copy/legacy-api-1.0.jar') == 'legacy.api'
        !file('build/runtime-copy/consumer-1.0.jar').exists()

        when:
        def application = run('run', 'startScripts')

        then:
        application.output.contains('Runtime names retained')
        compiledDescriptor().requires()*.name().contains('legacy.api')
        compiledDescriptor().requires().find { it.name() == 'consumer' }.modifiers()*.name() == ['STATIC']
        run('run', 'startScripts').output.contains('Configuration cache entry reused')
    }

    def 'analysis waits for project jars and updates downstream transforms on cache reuse'() {
        given:
        library()
        append('settings.gradle', "\ninclude 'consumer', 'legacy'\n")
        artifact('unrelated', 'unrelated/Type')
        write('legacy/build.gradle', "plugins { id 'java-library' }; version = '1.0'")
        write('legacy/src/main/java/legacy/Api.java', 'package legacy; public class Api {}')
        write('consumer/build.gradle', '''
            plugins { id 'java-library' }
            version = '1.0'
            dependencies { api project(':legacy') }
            tasks.named('jar', Jar) { from('descriptor') }
        ''')
        write('consumer/src/main/java/consumer/Api.java', 'package consumer; public class Api {}')
        def info = file('consumer/descriptor/module-info.class')
        info.parentFile.mkdirs()
        info.bytes = descriptor('consumer', ['legacy'])
        append('build.gradle', '''
            import org.gradle.api.artifacts.transform.*
            import org.gradle.api.artifacts.type.ArtifactTypeDefinition
            import java.util.jar.JarFile

            dependencies {
                api project(':consumer')
                implementation 'fixture:unrelated:1.0'
            }
            tasks.named('compileJava', java.modularity.automaticModuleNames.configureTask(configurations.compileClasspath))
            @CacheableTransform
            abstract class ReadAutomaticName implements TransformAction<TransformParameters.None> {
                @InputArtifact @PathSensitive(PathSensitivity.NAME_ONLY)
                abstract Provider<FileSystemLocation> getInputArtifact()
                void transform(TransformOutputs outputs) {
                    def input = inputArtifact.get().asFile
                    new JarFile(input).withCloseable { jar ->
                        outputs.file(input.name + '.name').text = jar.manifest.mainAttributes.getValue('Automatic-Module-Name') ?: 'unnamed'
                    }
                }
            }
            dependencies.registerTransform(ReadAutomaticName) {
                from.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'jar')
                to.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'module-name')
            }
            def names = configurations.runtimeClasspath.incoming.artifactView {
                attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'module-name')
            }.files
            tasks.register('copyNames', Copy) {
                from names
                into layout.buildDirectory.dir('names')
            }
            tasks.register('unused', JavaExec) { throw new GradleException('unused task realized') }
            configurations.resolvable('unused') { throw new GradleException('unused configuration realized') }
        ''')

        when:
        def result = run('jar', 'copyNames')

        then:
        result.task(':consumer:jar').outcome == TaskOutcome.SUCCESS
        result.task(':legacy:jar').outcome == TaskOutcome.SUCCESS
        file('build/names/legacy-1.0.jar.name').text == 'legacy'

        when:
        info.bytes = descriptor('consumer', [])
        def updated = run('jar', 'copyNames')

        then:
        updated.output.contains('Configuration cache entry reused')
        updated.task(':consumer:compileJava').outcome == TaskOutcome.UP_TO_DATE
        updated.task(':consumer:jar').outcome == TaskOutcome.SUCCESS
        file('build/names/legacy-1.0.jar.name').text == 'unnamed'
    }

    def 'runtime producer dependencies include compile requirements only when inference is enabled [infer: #infer]'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api')
        append('settings.gradle', "\ninclude 'consumer'\n")
        write('consumer/build.gradle', '''
            plugins { id 'java-library' }
            tasks.named('jar', Jar) { from('descriptor') }
        ''')
        write('consumer/src/main/java/consumer/Api.java', 'package consumer; public class Api {}')
        def info = file('consumer/descriptor/module-info.class')
        info.parentFile.mkdirs()
        info.bytes = descriptor('consumer', ['legacy.api'])
        append('build.gradle', "java.modularity.inferModulePath = ${infer}\n")
        append('build.gradle', '''
            dependencies {
                compileOnly project(':consumer')
                implementation 'fixture:legacy-api:1.0'
            }
            tasks.register('copyDependencies', Copy) {
                from configurations.runtimeClasspath
                into layout.buildDirectory.dir('resolved')
            }
            tasks.named('copyDependencies',
                java.modularity.automaticModuleNames.configureTask(configurations.runtimeClasspath))
        ''')

        when:
        def result = run('copyDependencies')

        then:
        (result.task(':consumer:jar') != null) == infer
        result.task(':compileJava') == null
        automaticName('build/resolved/legacy-api-1.0.jar') == (infer ? 'legacy.api' : null)
        run('copyDependencies').output.contains('Configuration cache entry reused')

        where:
        infer << [false, true]
    }

    def 'requirements from exploded modules name jar dependencies'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api')
        def info = file('exploded/module-info.class')
        info.parentFile.mkdirs()
        info.bytes = descriptor('exploded', ['legacy.api'])
        append('build.gradle', '''
            dependencies {
                implementation files('exploded')
                implementation 'fixture:legacy-api:1.0'
            }
        ''')
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        CLASSPATHS.each { name ->
            assert automaticName("build/resolved/${name}/legacy-api-1.0.jar") == 'legacy.api'
        }
    }

    def 'descriptor analysis observes other requested transforms'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api')
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['old.name']))
        dependsOnLegacy(consumer)
        def replacement = descriptor('consumer', ['legacy.api']).encodeBase64().toString()
        append('build.gradle', '''
            import org.gradle.api.artifacts.transform.*
            import org.gradle.api.artifacts.type.ArtifactTypeDefinition
            import org.gradle.api.attributes.Attribute
            import java.util.jar.JarEntry
            import java.util.jar.JarFile
            import java.util.jar.JarOutputStream

            @CacheableTransform
            abstract class RewriteDescriptor implements TransformAction<RewriteDescriptor.Parameters> {
                interface Parameters extends TransformParameters {
                    @Input Property<String> getDescriptor()
                }
                @InputArtifact @PathSensitive(PathSensitivity.NAME_ONLY)
                abstract Provider<FileSystemLocation> getInputArtifact()
                void transform(TransformOutputs outputs) {
                    def input = inputArtifact.get().asFile
                    if (input.name != 'consumer-1.0.jar') {
                        outputs.file(input)
                        return
                    }
                    new JarFile(input).withCloseable { source ->
                        new JarOutputStream(new FileOutputStream(outputs.file(input.name))).withCloseable { target ->
                            source.entries().each { entry ->
                                target.putNextEntry(new JarEntry(entry.name))
                                if (entry.name == 'module-info.class') {
                                    target.write(parameters.descriptor.get().decodeBase64())
                                } else {
                                    source.getInputStream(entry).withCloseable { target << it }
                                }
                                target.closeEntry()
                            }
                        }
                    }
                }
            }
            def rewritten = Attribute.of('fixture.rewritten', Boolean)
            dependencies.artifactTypes.maybeCreate('jar').attributes.attribute(rewritten, false)
            configurations.configureEach {
                if (canBeResolved) attributes.attribute(rewritten, true)
            }
        ''')
        append('build.gradle', """
            dependencies {
                api 'fixture:consumer:1.0'
                registerTransform(RewriteDescriptor) {
                    from.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'jar').attribute(rewritten, false)
                    to.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, 'jar').attribute(rewritten, true)
                    parameters.descriptor.set('${replacement}')
                }
            }
        """)
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        CLASSPATHS.each { name ->
            assert automaticName("build/resolved/${name}/legacy-api-1.0.jar") == 'legacy.api'
        }
    }

    def 'newer descriptor class versions can be inspected without loading their modules'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api')
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['legacy.api'], Opcodes.V25))
        dependsOnLegacy(consumer)
        append('build.gradle', "dependencies { api 'fixture:consumer:1.0' }")
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        automaticName('build/resolved/runtimeClasspath/legacy-api-1.0.jar') == 'legacy.api'
    }

    def 'the producer dependency convention is usable from Kotlin DSL'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api')
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['legacy.api']))
        dependsOnLegacy(consumer)
        file('build.gradle').delete()
        write('build.gradle.kts', '''
            plugins {
                `java-library`
                id("com.netflix.nebula.java-module")
            }
            repositories { maven { url = uri("repo") } }
            dependencies { api("fixture:consumer:1.0") }
            tasks.register<Copy>("copyDependencies") {
                from(configurations.runtimeClasspath)
                into(layout.buildDirectory.dir("resolved"))
            }
            tasks.named("copyDependencies", java.modularity.automaticModuleNames.configureTask(configurations.runtimeClasspath.get()))
        ''')

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        automaticName('build/resolved/legacy-api-1.0.jar') == 'legacy.api'
        run('copyDependencies').output.contains('Configuration cache entry reused')
    }

    def 'multi release requirements follow the consumer version [java: #javaVersion]'() {
        given:
        library()
        artifact('legacy-api', 'legacy/Api')
        def consumer = artifact('consumer', 'consumer/Api', descriptor('consumer', ['legacy.api'], Opcodes.V21), null, 21)
        dependsOnLegacy(consumer)
        append('build.gradle', """
            java.toolchain.languageVersion = JavaLanguageVersion.of(${javaVersion})
            dependencies { api 'fixture:consumer:1.0' }
        """)
        copies()

        expect:
        run('copyDependencies').task(':copyDependencies').outcome == TaskOutcome.SUCCESS
        automaticName('build/resolved/runtimeClasspath/legacy-api-1.0.jar') == (javaVersion >= 21 ? 'legacy.api' : null)

        where:
        javaVersion << [17, 21]
    }

    private void library() {
        javaProject()
        write('src/main/java/sample/Library.java', 'package sample; public class Library {}')
        append('build.gradle', "\nrepositories { maven { url = uri('repo') } }\n")
    }

    private void copies() {
        append('build.gradle', '''
            tasks.register('copyDependencies', Copy) {
                ['compileClasspath', 'runtimeClasspath', 'testCompileClasspath', 'testRuntimeClasspath'].each { name ->
                    into(name) { from configurations.named(name) }
                }
                into layout.buildDirectory.dir('resolved')
            }
        ''')
    }

    private String automaticName(String path) {
        new JarFile(file(path)).withCloseable { it.manifest.mainAttributes.getValue('Automatic-Module-Name') }
    }

    private void dependsOnLegacy(File consumer) {
        def pom = new File(consumer.parentFile, 'consumer-1.0.pom')
        pom.text = pom.text.replace('</project>', '''<dependencies><dependency>
            <groupId>fixture</groupId><artifactId>legacy-api</artifactId><version>1.0</version>
            </dependency></dependencies></project>''')
    }

    private File artifact(String name, String type, byte[] info = null, String automatic = null, int version = 0) {
        def target = module(name, '1.0', 'unused.name')
        def manifest = new Manifest()
        manifest.mainAttributes.put(Attributes.Name.MANIFEST_VERSION, '1.0')
        if (automatic != null) manifest.mainAttributes.putValue('Automatic-Module-Name', automatic)
        if (version > 0) manifest.mainAttributes.putValue('Multi-Release', 'true')
        def writer = new ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, type, null, 'java/lang/Object', null)
        writer.visitEnd()
        new JarOutputStream(new FileOutputStream(target), manifest).withCloseable { jar ->
            jar.putNextEntry(new JarEntry(type + '.class'))
            jar.write(writer.toByteArray())
            jar.closeEntry()
            if (info != null) {
                jar.putNextEntry(new JarEntry(version == 0 ? 'module-info.class' : "META-INF/versions/${version}/module-info.class"))
                jar.write(info)
                jar.closeEntry()
            }
        }
        target
    }

    private static byte[] descriptor(String name, List<String> requirements, int version = Opcodes.V17) {
        def writer = new ClassWriter(0)
        writer.visit(version, Opcodes.ACC_MODULE, 'module-info', null, null, null)
        def module = writer.visitModule(name, 0, null)
        module.visitRequire('java.base', Opcodes.ACC_MANDATED, null)
        requirements.each { module.visitRequire(it, 0, null) }
        module.visitEnd()
        writer.visitEnd()
        writer.toByteArray()
    }
}
