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
import java.util.jar.JarFile

@NullMarked
class JavaModulePluginSpec extends PluginFixture {
    def 'java-module is the only published plugin'() {
        expect:
        getClass().classLoader.getResource('META-INF/gradle-plugins/com.netflix.nebula.java-module.properties') != null
        getClass().classLoader.getResource('META-INF/gradle-plugins/com.netflix.nebula.java-access.properties') == null
    }

    def 'access configuration works with generation disabled [java first: #javaFirst]'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        def plugins = javaFirst
                ? "id 'java-library'; id 'com.netflix.nebula.java-module'"
                : "id 'com.netflix.nebula.java-module'; id 'java-library'"
        write('build.gradle', "plugins { ${plugins} }" + '''
            java.modularity.inferModulePath = false
            sourceSets.main.javaAccess.exports('java.base', 'jdk.internal.misc', 'ALL-UNNAMED')
        ''')
        write('src/main/java/sample/Library.java', '''
            package sample;
            public class Library {
                public static Object unsafe() { return jdk.internal.misc.Unsafe.getUnsafe(); }
            }
        ''')

        when:
        def result = run('jar')

        then:
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        !file('build/classes/module-info/module-info.class').exists()
        new JarFile(file('build/libs/library.jar')).withCloseable { jar ->
            def metadata = jar.getEntry('META-INF/com.netflix.module.ModuleRuntimeAccess.properties')
            assert metadata != null
            def properties = new Properties()
            jar.getInputStream(metadata).withCloseable { properties.load(it) }
            properties.getProperty('add-exports') == 'java.base/jdk.internal.misc=ALL-UNNAMED'
        }

        when:
        def replay = run('jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':jar').outcome == TaskOutcome.UP_TO_DATE

        where:
        javaFirst << [false, true]
    }

    def 'plugin is inert without Java [base plugin: #basePlugin, module first: #moduleFirst]'() {
        given:
        write('settings.gradle', "rootProject.name = 'library'")
        def plugins = ["id 'com.netflix.nebula.java-module'"]
        if (basePlugin != 'none') {
            plugins.add(moduleFirst ? 1 : 0, "id '${basePlugin}'")
        }
        write('build.gradle', "plugins { ${plugins.join('; ')} }\n" + '''
            assert !plugins.hasPlugin('java')
            assert !plugins.hasPlugin('java-library')
            assert !plugins.hasPlugin('application')
            assert !plugins.hasPlugin('maven-publish')
            assert !tasks.names.any { it in ['generateModuleInfo', 'compileModuleInfo', 'updateModuleInfo', 'generateJavaAccessMetadata'] }
            assert configurations.findByName('compileClasspath') == null
            def java = extensions.findByName('java')
            if (java != null) {
                assert java.sourceSets.empty
                assert java.modularity.extensions.findByName('descriptor') == null
                assert java.modularity.extensions.findByName('automaticModuleNames') == null
                assert java.modularity.extensions.findByName('configureArguments') == null
            }
            tasks.register('unusedCompiler', JavaCompile) {
                throw new GradleException('An unrelated compiler was realized')
            }
        ''')

        expect:
        run('help').task(':help').outcome == TaskOutcome.SUCCESS
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/reports/java-module').exists()
        run('help').output.contains('Configuration cache entry reused')

        where:
        [basePlugin, moduleFirst] << [['none', false]] + ['base', 'java-base', 'groovy-base', 'scala-base'].collectMany {
            [[it, false], [it, true]]
        }
    }

    def 'packaging includes the descriptor without adding it to source compilation'() {
        given:
        javaProject()
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library { public String value() { return "hello"; } }
        ''')
        write('src/main/java/sample/internal/Implementation.java', '''
            package sample.internal;
            public class Implementation {}
        ''')
        write('build.gradle', file('build.gradle').text + '''
            def descriptorSources = layout.buildDirectory.dir('generated/sources/module-info/main').get().asFile
            assert !sourceSets.main.allJava.srcDirs.contains(descriptorSources)
            assert !sourceSets.main.allSource.srcDirs.contains(descriptorSources)
            assert !sourceSets.main.java.srcDirs.contains(descriptorSources)
        ''')

        when:
        def first = run('jar')
        def descriptor = compiledDescriptor()

        then:
        descriptor.name() == 'com.example.library'
        descriptor.exports()*.source().toSet() == ['sample.api', 'sample.internal'].toSet()
        file('build/classes/java/main/sample/api/Library.class').isFile()
        file('build/generated/sources/module-info/main/module-info.java').isFile()
        first.output.contains('Configuration cache entry stored')
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getEntry('module-info.class') != null
        }

        when:
        def second = run('jar')

        then:
        second.output.contains('Configuration cache entry reused')
        second.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        second.task(':compileJava').outcome == TaskOutcome.UP_TO_DATE

        when:
        assert file('build/reports/java-module/main.txt').delete()
        def replay = run('jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'com.example.library'
    }

    def 'sources packaging consumes the task-backed descriptor source directory'() {
        given:
        javaProject()
        append('build.gradle', '\njava.withSourcesJar()\n')
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')

        when:
        def result = run('sourcesJar')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        new JarFile(file('build/libs/library-1.0-sources.jar')).withCloseable { jar ->
            jar.getEntry('module-info.java') != null && jar.getEntry('sample/api/Library.java') != null
        }
    }

    def 'readiness changes remove stale descriptors without cleaning'() {
        given:
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
        run('jar')
        assert file('build/classes/module-info/module-info.class').isFile()

        when:
        write('src/main/java/Legacy.java', 'public class Legacy {}')
        def unready = run('jar')

        then:
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/module-info/module-info.class').exists()
        file('build/classes/java/main/Legacy.class').isFile()
        unready.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains('unnamed package')
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar ->
            jar.getEntry('module-info.class') == null
        }

        when:
        assert file('src/main/java/Legacy.java').delete()
        run('jar')

        then:
        compiledDescriptor().name() == 'com.example.library'
    }

    def 'consumer compilation uses the normal producer output'() {
        given:
        write('settings.gradle', "rootProject.name = 'fixture'\ninclude 'library', 'consumer'")
        write('build.gradle', '')
        javaProject('library/')
        write('library/src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library { public String value() { return "hello"; } }
        ''')
        write('consumer/build.gradle', '''
            plugins { id 'java-library' }
            dependencies { implementation project(':library') }
        ''')
        write('consumer/src/main/java/module-info.java', 'module sample.consumer { requires com.example.library; }')
        write('consumer/src/main/java/sample/consumer/Consumer.java', '''
            package sample.consumer;
            public class Consumer { sample.api.Library value = new sample.api.Library(); }
        ''')

        expect:
        run(':consumer:compileJava').task(':consumer:compileJava').outcome == TaskOutcome.SUCCESS
        file('consumer/build/classes/java/main/module-info.class').isFile()
    }

    def 'consumer generated sources keep their producing task dependencies'() {
        given:
        javaProject()
        write('build.gradle', file('build.gradle').text + '''
            abstract class GenerateLibrary extends DefaultTask {
                @OutputDirectory abstract DirectoryProperty getDestinationDirectory()
                @TaskAction void generate() {
                    def source = destinationDirectory.file('sample/generated/Library.java').get().asFile
                    source.parentFile.mkdirs()
                    source.text = 'package sample.generated; public class Library {}'
                }
            }
            def generated = tasks.register('generateLibrary', GenerateLibrary) {
                destinationDirectory = layout.buildDirectory.dir('generated/sources/library')
            }
            sourceSets.main.java.srcDir(generated.flatMap { it.destinationDirectory })
        ''')

        when:
        def result = run('jar')

        then:
        result.task(':generateLibrary').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().exports()*.source() == ['sample.generated']
    }

    def 'an existing source descriptor is not replaced'() {
        given:
        javaProject()
        write('src/main/java/module-info.java', 'module existing.library { exports sample.api; }')
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'existing.library'
        !file('build/generated/sources/module-info/main/module-info.java').exists()
    }

    def 'the Java plugin may be applied after the module plugin'() {
        given:
        javaProject()
        write('build.gradle', '''
            plugins {
                id 'com.netflix.nebula.java-module'
                id 'java-library'
            }
            group = 'com.example'
            version = '1.0'
        ''')
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'com.example.library'
    }

    def 'descriptor outputs are restored from the build cache'() {
        given:
        javaProject()
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
        run('jar', '--build-cache')

        when:
        def restored = run('clean', 'jar', '--build-cache')

        then:
        restored.task(':generateModuleInfo').outcome == TaskOutcome.FROM_CACHE
        file('build/module-info/main/module-info.java').isFile()
        compiledDescriptor().name() == 'com.example.library'
    }

    def 'normal compilation uses the configured toolchain'() {
        given:
        javaProject()
        write('build.gradle', file('build.gradle').text + '''
            java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
        ''')
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library {
                public String value(Object value) {
                    return switch (value) {
                        case String text -> text;
                        default -> "";
                    };
                }
            }
        ''')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/classes/module-info/module-info.class').withDataInputStream {
            it.readInt()
            it.readUnsignedShort()
            it.readUnsignedShort() == 65
        }
        file('build/generated/sources/module-info/main/module-info.java').text.contains('module com.example.library')
    }

    def 'an empty project produces a module with no packages [#javaPlugin]'() {
        given:
        javaProject()
        write('build.gradle', file('build.gradle').text.replace("id 'java-library'", "id '${javaPlugin}'"))

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.NO_SOURCE
        compiledDescriptor().name() == 'com.example.library'
        compiledDescriptor().packages().empty
        compiledDescriptor().requires()*.name() == ['java.base']

        where:
        javaPlugin << ['java', 'java-library']
    }

    def 'the generation task retains its name input for composition'() {
        given:
        javaProject()
        append('build.gradle', "\ntasks.named('generateModuleInfo') { moduleName = 'custom.library' }\n")
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'custom.library'
    }

    def 'an invalid derived module name is a readiness violation'() {
        given:
        javaProject()
        append('build.gradle', "\ngroup = 'com.class'\n")
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains("Invalid module name 'com.class.library'")
        !file('build/classes/module-info/module-info.class').exists()
        file('build/classes/java/main/sample/api/Library.class').isFile()
    }

    def 'a pre-module target withholds the descriptor: #configuration'() {
        given:
        javaProject()
        write('build.gradle', file('build.gradle').text + "\ntasks.compileJava { ${configuration} }")
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.contains('target of Java 9 or newer')
        !file('build/classes/module-info/module-info.class').exists()
        file('build/classes/java/main/sample/api/Library.class').isFile()

        where:
        configuration << ['options.release = 8', "sourceCompatibility = '1.8'"]
    }

    def 'unnamed dependencies remain on the classpath alongside the generated descriptor'() {
        given:
        javaProject()
        def library = file('libs/dependency.jar')
        library.parentFile.mkdirs()
        new java.util.jar.JarOutputStream(new FileOutputStream(library)).close()
        write('build.gradle', file('build.gradle').text + "\ndependencies { implementation files('libs/dependency.jar') }")
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')

        expect:
        run('jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        file('build/reports/java-module/main.txt').text.startsWith('ready\n')
        compiledDescriptor().requires()*.name() == ['java.base']
        file('build/module-info/main/module-info.java').isFile()
        file('build/classes/java/main/sample/api/Library.class').isFile()
    }

}
