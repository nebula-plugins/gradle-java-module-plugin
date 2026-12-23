/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.jspecify.annotations.NullMarked

import java.util.jar.JarFile
import java.util.jar.JarOutputStream

@NullMarked
class ModulePreflightSpec extends PluginFixture {
    def 'generation analyzes compiled classes without compiling the descriptor'() {
        given:
        library()
        def dependency = module('dependency', '1.0', 'fixture.dependency')
        append('build.gradle', """
            assert !tasks.names.contains('validateModuleInfo')
            dependencies { implementation files('${relative(dependency)}') }
            tasks.compileJava.modularity.inferModulePath = !providers.gradleProperty('classpathOnly').isPresent()
        """)

        when:
        def generated = run(':generateModuleInfo')

        then:
        generated.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().startsWith('ready\n')
        file('build/generated/sources/module-info/main/module-info.java').isFile()
        file('build/module-info/main/module-info.java').isFile()
        generated.task(':compileJava').outcome == TaskOutcome.SUCCESS
        generated.task(':compileModuleInfo') == null
        file('build/classes/java/main/sample/api/Library.class').isFile()
        !file('build/classes/module-info/module-info.class').exists()

        when:
        run(':generateModuleInfo', '-PclasspathOnly')

        then:
        report() == 'disabled\nModule-path inference is disabled.\n'
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/module-info/main/classes/module-info.class').exists()
    }

    def 'consumers of all Java compilation tasks do not schedule source descriptor updates'() {
        given:
        library()
        append('build.gradle', '''
            tasks.register('compileAll') {
                dependsOn(tasks.withType(JavaCompile))
            }
        ''')

        when:
        def result = run('compileAll')

        then:
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        result.task(':updateModuleInfo') == null
        compiledDescriptor().name() == 'com.example.library'
        !file('src/main/java/module-info.java').exists()

        when:
        def replay = run('compileAll')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':updateModuleInfo') == null
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'the probe honors main compiler options without adopting its failure policy: #mode'() {
        given:
        library()
        append('build.gradle', """
            java.modularity.descriptor.requires('java.logging')
            tasks.named('compileJava') {
                ${configuration}
                options.failOnError = false
                options.compilerArgs.add('--limit-modules=' +
                    (providers.gradleProperty('allowLogging').isPresent() ? 'java.base,java.logging' : 'java.base'))
            }
        """)

        when:
        def limited = run('generateModuleInfo')

        then:
        limited.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().contains('Module graph analysis failed')
        !file('build/generated/sources/module-info/main/module-info.java').exists()

        when:
        def allowed = run('generateModuleInfo', '-PallowLogging')

        then:
        allowed.task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().startsWith('ready\n')
        file('build/generated/sources/module-info/main/module-info.java').isFile()
        run('generateModuleInfo', '-PallowLogging').output.contains('Configuration cache entry reused')

        where:
        mode           | configuration
        'compiler API' | 'options.fork = false'
        'daemon'       | 'options.fork = true'
        'command line' | 'options.fork = true; options.forkOptions.executable = javaCompiler.get().executablePath.asFile.absolutePath'
    }

    def 'graph analysis resolves relative compiler paths against the project directory'() {
        given:
        library()
        def systemImage = relative(new File(System.getProperty('java.home')))
        append('build.gradle', """
            java.modularity.descriptor.requires('java.logging')
            tasks.named('compileJava') {
                options.fork = true
                options.forkOptions.executable = javaCompiler.get().executablePath.asFile.absolutePath
                options.compilerArgs.add('--system=${systemImage}')
            }
        """)

        when:
        def result = run('generateModuleInfo')

        then:
        report().startsWith('ready\n')
        file('build/generated/sources/module-info/main/module-info.java').isFile()
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        run('generateModuleInfo').output.contains('Configuration cache entry reused')
    }

    def 'unexpected compiler configuration errors are not readiness violations'() {
        given:
        library()
        append('build.gradle', """
            tasks.named('compileJava') { options.compilerArgs.add('--not-a-javac-option') }
        """)

        when:
        run('generateModuleInfo')

        then:
        def failure = thrown(UnexpectedBuildFailure)
        failure.buildResult.task(':compileJava').outcome == TaskOutcome.FAILED
        failure.buildResult.task(':generateModuleInfo') == null
        failure.buildResult.output.contains('invalid flag: --not-a-javac-option')
        !file('build/reports/java-module/main.txt').exists()
    }

    def 'removing all project sources keeps a descriptor without stale packages'() {
        given:
        library()
        run(':jar')
        assert file('build/classes/module-info/module-info.class').isFile()

        when:
        assert file('src/main/java/sample/api/Library.java').delete()
        run(':jar')

        then:
        file('build/generated/sources/module-info/main/module-info.java').isFile()
        file('build/module-info/main/module-info.java').isFile()
        compiledDescriptor().packages().empty
        compiledDescriptor().exports().empty
        report() == 'ready\ncom.example.library\n'

        when:
        def empty = run(':jar')

        then:
        empty.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        empty.task(':compileJava').outcome == TaskOutcome.NO_SOURCE
    }

    def 'a valid graph exposes the full descriptor to descriptor compilation'() {
        given:
        library()
        module('dependency', '1.0', 'fixture.dependency')
        append('build.gradle', """
            repositories { maven { url = uri('repo') } }
            dependencies { api 'fixture:dependency:1.0' }
        """)

        when:
        def result = run(':jar')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires().find { it.name() == 'fixture.dependency' }.modifiers()*.name() == ['TRANSITIVE']
        file('build/tmp/generateModuleInfo/probe/module-info.java').text.contains('requires transitive fixture.dependency;')
        !file('build/tmp/generateModuleInfo/probe/module-info.java').text.contains('exports')
        !file('build/module-info/main/classes').exists()
        !file('build/module-info/main/classes/sample/api/Library.class').exists()
        file('build/classes/java/main/sample/api/Library.class').isFile()
        report() == 'ready\ncom.example.library\n'
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar -> jar.getEntry('module-info.class') != null }

        when:
        def replay = run(':jar')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
    }

    def 'Gradle implementation dependencies need not be on the downstream compile path'() {
        given:
        library()
        producer('implementation', 'module fixture.implementation {}')
        producer('dependency', 'module fixture.dependency { requires fixture.implementation; exports fixture.dependency; }')
        append('dependency/build.gradle', "\ndependencies { implementation project(':implementation') }\n")
        append('build.gradle', "\ndependencies { api project(':dependency') }\n")
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library { public fixture.dependency.Type value; }
        ''')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().requires()*.name().contains('fixture.dependency')
        report().startsWith('ready\n')
    }

    def 'classes using packages a dependency does not export keep the project on the classpath'() {
        given:
        library()
        hiddenPackageProducer('module fixture.dependency { exports fixture.dependency; }')
        write('src/main/java/sample/api/Creates.java', '''
            package sample.api;
            public class Creates { Object create() { return new fixture.dependency.internal.Hidden(); } }
        ''')
        write('src/main/java/sample/api/Declares.java', '''
            package sample.api;
            public class Declares { public java.util.List<fixture.dependency.internal.Hidden> values; }
        ''')

        when:
        def result = run(':jar')

        then:
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().startsWith('unready\n')
        report().contains("Module 'fixture.dependency' does not export package 'fixture.dependency.internal' to 'com.example.library': "
                + 'sample.api.Creates uses fixture.dependency.internal.Hidden, sample.api.Declares uses fixture.dependency.internal.Hidden.')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        run(':jar').output.contains('Configuration cache entry reused')
    }

    def 'qualified exports and string literals do not block readiness'() {
        given:
        library()
        hiddenPackageProducer('''module fixture.dependency {
            exports fixture.dependency;
            exports fixture.dependency.internal to com.example.library;
            exports fixture.dependency.other to com.example.other;
        }''')
        write('dependency/src/main/java/fixture/dependency/other/Other.java', 'package fixture.dependency.other; public class Other {}')
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library {
                public fixture.dependency.internal.Hidden hidden = new fixture.dependency.internal.Hidden();
                public fixture.dependency.Type type;
                public String name = "Lfixture/dependency/other/Other;";
                public String className = "fixture.dependency.other.Other";
            }
        ''')

        expect:
        run(':jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().startsWith('ready\n')
        compiledDescriptor().requires()*.name().contains('fixture.dependency')
    }

    def 'compiler export grants allow access to packages a dependency does not export'() {
        given:
        library()
        hiddenPackageProducer('module fixture.dependency { exports fixture.dependency; }')
        append('build.gradle', '''
            tasks.named('compileJava') {
                options.compilerArgs.addAll(['--add-exports', 'fixture.dependency/fixture.dependency.internal=com.example.library'])
            }
        ''')
        write('src/main/java/sample/api/Library.java', '''
            package sample.api;
            public class Library { Object create() { return new fixture.dependency.internal.Hidden(); } }
        ''')

        when:
        run(':generateModuleInfo')

        then:
        report().startsWith('ready\n')
    }

    def 'runtime project jars are built before generation for #javaPlugin'() {
        given:
        library(javaPlugin)
        producer('missing', 'module fixture.missing {}')
        producer('dependency', 'module fixture.dependency { requires fixture.missing; }')
        append('dependency/build.gradle', "\ndependencies { compileOnly project(':missing') }\n")
        append('build.gradle', "\ndependencies { runtimeOnly project(':dependency') }\n")

        when:
        def result = run(':generateModuleInfo')

        then:
        result.task(':dependency:jar').outcome == TaskOutcome.SUCCESS
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report().contains('Runtime module graph analysis failed')
        report().contains('fixture.missing')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        run(':generateModuleInfo').output.contains('Configuration cache entry reused')

        where:
        javaPlugin << ['java', 'java-library']
    }

    def 'missing static requirements of binary dependencies remain optional'() {
        given:
        library()
        producer('missing', 'module fixture.missing {}')
        producer('dependency', 'module fixture.dependency { requires static fixture.missing; }')
        append('dependency/build.gradle', "\ndependencies { compileOnly project(':missing') }\n")
        run(':dependency:jar')
        addFiles('dependency')

        expect:
        run(':jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'com.example.library'
        report().startsWith('ready\n')
    }

    def 'missing static transitive requirements of binary dependencies block readiness'() {
        given:
        library()
        producer('missing', 'module fixture.missing {}')
        producer('dependency', 'module fixture.dependency { requires static transitive fixture.missing; }')
        append('dependency/build.gradle', "\ndependencies { compileOnlyApi project(':missing') }\n")
        run(':dependency:jar')
        addFiles('dependency')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().contains('module not found: fixture.missing')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'present binary static requirements participate in cycle detection'() {
        given:
        library()
        producer('placeholder', 'module com.example.library {}')
        producer('tail', 'module fixture.tail { requires com.example.library; }')
        producer('dependency', 'module fixture.dependency { requires static fixture.tail; }')
        append('tail/build.gradle', "\ndependencies { compileOnly project(':placeholder') }\n")
        append('dependency/build.gradle', "\ndependencies { compileOnly project(':tail') }\n")
        run(':dependency:jar', ':tail:jar')
        addFiles('dependency', 'tail')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().contains('cyclic dependence')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'cyclic graph transitions remove stale descriptors without cleaning'() {
        given:
        library()
        module('regular', '1.0', 'fixture.dependency')
        producer('placeholder', 'module com.example.library {}')
        producer('dependency', 'module fixture.dependency { requires com.example.library; }')
        append('dependency/build.gradle', "\ndependencies { compileOnly project(':placeholder') }\n")
        run(':dependency:jar')
        append('build.gradle', '''
            def artifact = providers.gradleProperty('cycle').isPresent()
                ? 'dependency/build/libs/dependency-1.0.jar'
                : 'repo/fixture/regular/1.0/regular-1.0.jar'
            dependencies { implementation files(artifact) }
        ''')
        run(':jar')
        assert file('build/classes/module-info/module-info.class').isFile()

        when:
        run(':jar', '-Pcycle')

        then:
        report().contains('cyclic dependence')
        report().contains('Module graph analysis failed')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/module-info/module-info.class').exists()
        !file('build/module-info/main/classes/module-info.class').exists()
        new JarFile(file('build/libs/library-1.0.jar')).withCloseable { jar -> jar.getEntry('module-info.class') == null }

        when:
        def replay = run(':jar', '-Pcycle')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        report().contains('Module graph analysis failed')

        when:
        run(':jar')

        then:
        compiledDescriptor().name() == 'com.example.library'
        !file('build/module-info/main/classes').exists()
    }

    def 'duplicate module identities cannot be hidden by module finder shadowing'() {
        given:
        library()
        def first = module('first', '1.0', 'fixture.duplicate')
        def second = module('second', '1.0', 'fixture.duplicate')
        append('build.gradle', "dependencies { implementation files('${relative(first)}', '${relative(second)}') }")

        when:
        run(':jar')

        then:
        report().contains("Duplicate module name 'fixture.duplicate'")
        report().contains('first-1.0.jar')
        report().contains('second-1.0.jar')
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'concealed dependency packages must not overlap'() {
        given:
        library()
        producer('left', 'module fixture.left {}', 'hidden', 'Left')
        producer('right', 'module fixture.right {}', 'hidden', 'Right')
        run(':left:jar', ':right:jar')
        addFiles('left', 'right')

        when:
        run(':jar')

        then:
        report().contains("Split package 'hidden'")
        report().contains('fixture.left')
        report().contains('fixture.right')
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'project packages must not overlap concealed dependency packages'() {
        given:
        library()
        producer('dependency', 'module fixture.dependency {}', 'sample.api', 'Dependency')
        run(':dependency:jar')
        addFiles('dependency')

        when:
        run(':jar')

        then:
        report().contains("Split package 'sample.api'")
        report().contains('com.example.library')
        report().contains('fixture.dependency')
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'unnamed transitive dependencies stay on the classpath without blocking named requirements'() {
        given:
        library()
        module('direct', '1.0', 'fixture.direct')
        module('legacy', '1.0', 'unused.name')
        new JarOutputStream(new FileOutputStream(file('repo/fixture/legacy/1.0/legacy-1.0.jar'))).close()
        write('repo/fixture/direct/1.0/direct-1.0.pom', '''
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
            <artifactId>direct</artifactId><version>1.0</version>
            <dependencies><dependency><groupId>fixture</groupId><artifactId>legacy</artifactId>
            <version>1.0</version></dependency></dependencies></project>
        ''')
        append('build.gradle', """
            repositories { maven { url = uri('repo') } }
            dependencies { implementation 'fixture:direct:1.0' }
        """)

        when:
        run(':jar')

        then:
        report().startsWith('ready\n')
        compiledDescriptor().requires()*.name().contains('fixture.direct')
        !compiledDescriptor().requires()*.name().contains('legacy')
    }

    def 'generation derives package names from compiled classes rather than source layout'() {
        given:
        library()
        write('src/main/java/sample/api/Library.java', 'package actual.api; public class Library {}')

        when:
        def result = run(':generateModuleInfo')

        then:
        result.task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().startsWith('ready\n')
        file('build/generated/sources/module-info/main/module-info.java').text.contains('exports actual.api;')
        !file('build/generated/sources/module-info/main/module-info.java').text.contains('exports sample.api;')
        file('build/classes/java/main/actual/api/Library.class').isFile()
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'package conventions follow configured source roots and source removal'() {
        given:
        library()
        append('build.gradle', "\nsourceSets.main.java.setSrcDirs(['custom/java', 'other/java'])\n")
        write('custom/java/alpha/api/One.java', 'package alpha.api; public class One {}')
        write('other/java/beta/internal/Two.java', 'package beta.internal; public class Two {}')

        when:
        run(':generateModuleInfo')

        then:
        file('build/generated/sources/module-info/main/module-info.java').text.contains('exports alpha.api;')
        file('build/generated/sources/module-info/main/module-info.java').text.contains('exports beta.internal;')
        !file('build/generated/sources/module-info/main/module-info.java').text.contains('sample.api')

        when:
        assert file('other/java/beta/internal/Two.java').delete()
        def changed = run(':generateModuleInfo')

        then:
        changed.output.contains('Configuration cache entry reused')
        changed.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        !file('build/generated/sources/module-info/main/module-info.java').text.contains('beta.internal')
    }

    def 'manual generation preserves an invalid source descriptor when source compilation fails'() {
        given:
        library()
        run(':generateModuleInfo')
        write('src/main/java/module-info.java', 'This descriptor is left to normal compilation.')

        when:
        run(':generateModuleInfo')

        then:
        def failure = thrown(UnexpectedBuildFailure)
        failure.buildResult.task(':compileJava').outcome == TaskOutcome.FAILED
        failure.buildResult.task(':generateModuleInfo') == null
        file('src/main/java/module-info.java').text == 'This descriptor is left to normal compilation.'
    }

    def 'incoming module metadata uses the selected compilation toolchain'() {
        given:
        library()
        producer('dependency', 'module fixture.dependency {}')
        append('dependency/build.gradle', '\njava.toolchain.languageVersion = JavaLanguageVersion.of(21)\n')
        append('build.gradle', '''
            java.toolchain.languageVersion = JavaLanguageVersion.of(21)
            dependencies { api project(':dependency') }
        ''')

        expect:
        run(':jar').task(':dependency:compileJava').outcome == TaskOutcome.SUCCESS
        file('build/generated/sources/module-info/main/module-info.java').text.contains('requires transitive fixture.dependency;')
        file('build/classes/module-info/module-info.class').withDataInputStream {
            it.readInt()
            it.readUnsignedShort()
            it.readUnsignedShort() == 65
        }
        report().startsWith('ready\n')
    }

    def 'graph analysis follows late main compiler configuration: #configuration'() {
        given:
        library()
        append('build.gradle', """
            tasks.named('generateModuleInfo').get()
            tasks.compileJava { ${configuration} }
        """)

        expect:
        run(':jar').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        !file('build/module-info/main/classes').exists()
        file('build/classes/module-info/module-info.class').withDataInputStream {
            it.readInt()
            it.readUnsignedShort()
            it.readUnsignedShort() == 53
        }

        where:
        configuration << ["options.release = 9", "sourceCompatibility = '9'; targetCompatibility = '9'"]
    }

    def 'global compiler conventions cannot make graph violations fail the build'() {
        given:
        library()
        producer('placeholder', 'module com.example.library {}')
        producer('dependency', 'module fixture.dependency { requires com.example.library; }')
        append('dependency/build.gradle', "\ndependencies { compileOnly project(':placeholder') }\n")
        run(':dependency:jar')
        addFiles('dependency')
        append('build.gradle', '''
            tasks.withType(JavaCompile).configureEach {
                options.failOnError = true
                options.incremental = true
            }
        ''')

        expect:
        run(':jar').task(':compileJava').outcome == TaskOutcome.SUCCESS
        report().contains('Module graph analysis failed')
        !file('build/classes/module-info/module-info.class').exists()
    }

    def 'disabling module path inference removes stale outputs and recovers without cleaning'() {
        given:
        library()
        def dependency = module('dependency', '1.0', 'fixture.dependency')
        append('build.gradle', """
            dependencies { implementation files('${relative(dependency)}') }
            tasks.compileJava.modularity.inferModulePath = !providers.gradleProperty('classpathOnly').isPresent()
        """)
        run(':jar')
        assert file('build/classes/module-info/module-info.class').isFile()

        when:
        def disabled = run(':jar', '-PclasspathOnly')

        then:
        !disabled.output.contains('Module graph analysis failed')
        disabled.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        report() == 'disabled\nModule-path inference is disabled.\n'
        !file('build/module-info/main/classes/module-info.class').exists()
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !file('build/classes/module-info/module-info.class').exists()
        file('build/classes/java/main/sample/api/Library.class').isFile()

        when:
        def replay = run(':jar', '-PclasspathOnly')

        then:
        replay.task(':generateModuleInfo').outcome == TaskOutcome.UP_TO_DATE
        replay.output.contains('Configuration cache entry reused')
        report() == 'disabled\nModule-path inference is disabled.\n'

        when:
        run(':jar')

        then:
        compiledDescriptor().name() == 'com.example.library'
    }

    def 'the preflight outputs can be restored from the build cache'() {
        given:
        library()
        run(':jar', '--build-cache')

        when:
        def restored = run('clean', ':jar', '--build-cache')

        then:
        restored.task(':generateModuleInfo').outcome == TaskOutcome.FROM_CACHE
        compiledDescriptor().name() == 'com.example.library'
        report().startsWith('ready\n')
        !file('build/tmp/generateModuleInfo/probe/module-info.java').exists()
    }

    private void library(String javaPlugin = 'java-library') {
        javaProject()
        file('build.gradle').text = file('build.gradle').text.replace("id 'java-library'", "id '${javaPlugin}'")
        write('src/main/java/sample/api/Library.java', 'package sample.api; public class Library {}')
    }

    private void producer(String name, String descriptor, String packageName = "fixture.${name}", String className = 'Type') {
        append('settings.gradle', "\ninclude '${name}'\n")
        write(name + '/build.gradle', """
            plugins { id 'java-library' }
            group = 'fixture'
            version = '1.0'
        """)
        write(name + '/src/main/java/module-info.java', descriptor)
        write(name + '/src/main/java/' + packageName.replace('.', '/') + '/' + className + '.java',
            "package ${packageName}; public class ${className} {}")
    }

    private void hiddenPackageProducer(String descriptor) {
        producer('dependency', descriptor)
        write('dependency/src/main/java/fixture/dependency/internal/Hidden.java',
            'package fixture.dependency.internal; public class Hidden {}')
        append('build.gradle', "\ndependencies { api project(':dependency') }\n")
    }

    private void addFiles(String... names) {
        def artifacts = names.collect { "'${it}/build/libs/${it}-1.0.jar'" }.join(', ')
        append('build.gradle', "\ndependencies { implementation files(${artifacts}) }\n")
    }

    private String relative(File artifact) {
        directory.toPath().relativize(artifact.toPath()).toString()
    }

    private String report() {
        file('build/reports/java-module/main.txt').text
    }
}
