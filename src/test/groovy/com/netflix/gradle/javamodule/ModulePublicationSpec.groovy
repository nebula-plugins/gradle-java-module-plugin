/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import com.sun.net.httpserver.HttpServer
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jspecify.annotations.NullMarked

import javax.xml.parsers.DocumentBuilderFactory

@NullMarked
class ModulePublicationSpec extends PluginFixture {
    def 'the published marker comes from the packaged explicit descriptor'() {
        given:
        publishingProject()

        when:
        def generated = run('generatePomFileForMavenJavaPublication')

        then:
        generated.task(':jar').outcome == TaskOutcome.SUCCESS
        marker() == 'com.example.library'
        pomProperty('retained') == 'value'

        when:
        def replay = run('generatePomFileForMavenJavaPublication')

        then:
        replay.output.contains('Configuration cache entry reused')
        marker() == 'com.example.library'
    }

    def 'published metadata is consumed by the next version of the project'() {
        given:
        publishingProject()
        append('build.gradle', """
            publishing.repositories { maven { name = 'fixture'; url = uri('repo') } }
        """)

        when:
        run('publishMavenJavaPublicationToFixtureRepository')

        then:
        file('repo/com/example/library/1.0/library-1.0.pom').text.contains('<module.name>com.example.library</module.name>')

        when:
        append('build.gradle', """
            version = '2.0'
            java.modularity.inferModulePath = false
        """)
        def next = failing('jar', '--refresh-dependencies')

        then:
        next.output.contains('Module descriptor is required but the project is not ready')
        next.task(':jar') == null
    }

    def 'lazily registered publications contribute to the readiness convention'() {
        given:
        publishingProject()
        previous('other.library', 'com.example', 'other-library')
        append('build.gradle', """
            publishing.publications.register('other', MavenPublication) {
                from components.java
                artifactId = 'other-library'
            }
            java.modularity.inferModulePath = false
        """)

        expect:
        failing('generateModuleInfo').output.contains('Module descriptor is required but the project is not ready')
    }

    def 'publishing follows actual readiness without marking automatic modules'() {
        given:
        publishingProject()
        append('build.gradle', """
            java.modularity.inferModulePath = providers.gradleProperty('classpathOnly').map { false }.orElse(true)
        """)

        expect:
        run('generatePomFileForMavenJavaPublication').task(':jar').outcome == TaskOutcome.SUCCESS
        marker() == 'com.example.library'

        when:
        run('generatePomFileForMavenJavaPublication', '-PclasspathOnly')

        then:
        marker() == null
        pomProperty('retained') == 'value'

        when:
        run('generatePomFileForMavenJavaPublication')

        then:
        marker() == 'com.example.library'
    }

    def 'the marker honors checked in descriptor identities from a newer toolchain'() {
        given:
        publishingProject()
        write('src/main/java/module-info.java', 'module checked.library { exports example; }')
        append('build.gradle', '\njava.toolchain.languageVersion = JavaLanguageVersion.of(21)\n')

        when:
        def result = run('generatePomFileForMavenJavaPublication')

        then:
        result.task(':generateModuleInfo') == null
        marker() == 'checked.library'
        run('generatePomFileForMavenJavaPublication').output.contains('Configuration cache entry reused')
    }

    def 'excluding the descriptor from the main jar omits the marker'() {
        given:
        publishingProject()
        append('build.gradle', "\ntasks.jar { exclude('module-info.class') }\n")

        when:
        run('generatePomFileForMavenJavaPublication')

        then:
        compiledDescriptor().name() == 'com.example.library'
        marker() == null
    }

    def 'previous metadata requires readiness without downloading jars or transitive dependencies'() {
        given:
        publishingProject()
        previous('com.example.library')
        append('build.gradle', "\njava.modularity.descriptor.requires('missing.system.module')\n")

        when:
        def result = failing('generateModuleInfo')
        def replay = failing('generateModuleInfo')

        then:
        result.output.contains('Module descriptor is required but the project is not ready')
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('Module descriptor is required but the project is not ready')
        !file('build/generated/sources/module-info/main/module-info.java').exists()
        !result.output.contains('library-1.0.jar')
        !result.output.contains('absent:dependency')
    }

    def 'removing all sources preserves a previously published module'() {
        given:
        publishingProject()
        previous('com.example.library')
        run('jar')
        assert file('src/main/java/example/Library.java').delete()

        when:
        def result = run('generatePomFileForMavenJavaPublication')

        then:
        result.task(':jar').outcome == TaskOutcome.SUCCESS
        compiledDescriptor().name() == 'com.example.library'
        compiledDescriptor().packages().empty
        marker() == 'com.example.library'
    }

    def 'missing publications and unmarked metadata allow lenient generation: #history'() {
        given:
        publishingProject()
        if (history == 'unmarked') {
            previous('')
        }
        append('build.gradle', "\njava.modularity.descriptor.requires('missing.system.module')\n")

        when:
        def result = run('generateModuleInfo')
        def replay = run('generateModuleInfo')

        then:
        result.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        replay.output.contains('Configuration cache entry reused')
        !file('build/generated/sources/module-info/main/module-info.java').exists()

        where:
        history << ['missing', 'unmarked']
    }

    def 'consumption uses publication coordinates and settings managed repositories'() {
        given:
        publishingProject()
        previous('published.library', 'published.example', 'published-library')
        append('build.gradle', """
            publishing.publications.mavenJava {
                groupId = 'published.example'
                artifactId = 'published-library'
            }
            java.modularity.inferModulePath = false
        """)

        when:
        def result = failing('generateModuleInfo')

        then:
        result.output.contains('Module descriptor is required but the project is not ready')
        result.output.contains('Module-path inference is disabled')
    }

    def 'unrelated publications neither publish nor consume the module marker'() {
        given:
        publishingProject()
        previous('unrelated.platform', 'com.example', 'platform')
        append('build.gradle', """
            publishing.publications {
                platform(MavenPublication) {
                    artifactId = 'platform'
                    pom.packaging = 'pom'
                }
            }
            java.modularity.descriptor.requires('missing.system.module')
        """)

        when:
        def result = run('generatePomFileForPlatformPublication')

        then:
        result.task(':generateModuleInfo') == null
        result.task(':jar') == null
        marker('platform') == null

        when:
        def generated = run('generateModuleInfo')

        then:
        generated.task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        !file('build/generated/sources/module-info/main/module-info.java').exists()
    }

    def 'history reads the pom even when Gradle module metadata is also published'() {
        given:
        publishingProject()
        previous('com.example.library')
        def pom = file('repo/com/example/library/1.0/library-1.0.pom')
        pom.text = pom.text.replace('<properties>', '<!-- do_not_remove: published-with-gradle-metadata --><properties>')
        write('repo/com/example/library/1.0/library-1.0.module', '''
            {"formatVersion":"1.1","component":{"group":"com.example","module":"library","version":"1.0",
             "attributes":{"org.gradle.status":"release"}},
             "variants":[{"name":"runtimeElements","attributes":{"org.gradle.usage":"java-runtime"},
             "files":[{"name":"library-1.0.jar","url":"library-1.0.jar","size":0}]}]}
        ''')
        append('build.gradle', '\njava.modularity.inferModulePath = false\n')

        expect:
        failing('generateModuleInfo').output.contains('Module descriptor is required but the project is not ready')
    }

    def 'help updates and explicit source compilation do not resolve history'() {
        given:
        publishingProject()
        def requests = Collections.synchronizedList([])
        def server = errorRepository(500, requests)
        replaceRepository(server)

        expect:
        run('help').task(':generateModuleInfo') == null
        run('updateModuleInfo').task(':generateModuleInfo') == null
        run('generatePomFileForMavenJavaPublication').task(':generateModuleInfo') == null
        requests.empty
        marker() == 'com.example.library'

        cleanup:
        server.stop(0)
    }

    def 'without publishing generation does not resolve publication history'() {
        given:
        javaProject()
        write('src/main/java/example/Library.java', 'package example; public class Library {}')
        def requests = Collections.synchronizedList([])
        def server = errorRepository(500, requests)
        append('build.gradle', """
            repositories { maven { url = uri('http://localhost:${server.address.port}'); allowInsecureProtocol = true } }
        """)

        expect:
        run('generateModuleInfo').task(':generateModuleInfo').outcome == TaskOutcome.SUCCESS
        requests.empty

        cleanup:
        server.stop(0)
    }

    def 'repository errors are not mistaken for absent publication metadata: #status'() {
        given:
        publishingProject()
        def requests = Collections.synchronizedList([])
        def server = errorRepository(status, requests)
        replaceRepository(server)

        when:
        def result = failing('generateModuleInfo')

        then:
        !requests.empty
        result.output.contains('Could not resolve')
        result.output.contains(status.toString())
        !file('build/generated/sources/module-info/main/module-info.java').exists()

        cleanup:
        server.stop(0)

        where:
        status << [401, 500]
    }

    private void publishingProject() {
        javaProject()
        write('src/main/java/example/Library.java', 'package example; public class Library {}')
        append('build.gradle', '''
            apply plugin: 'maven-publish'
            publishing {
                publications {
                    mavenJava(MavenPublication) {
                        from components.java
                        pom.properties.put('retained', 'value')
                    }
                }
            }
        ''')
        append('settings.gradle', """
            dependencyResolutionManagement {
                repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
                repositories { maven { url = uri('repo') } }
            }
        """)
    }

    private void previous(String name, String group = 'com.example', String artifact = 'library') {
        def base = 'repo/' + group.replace('.', '/') + '/' + artifact
        write(base + '/maven-metadata.xml', """
            <metadata><groupId>${group}</groupId><artifactId>${artifact}</artifactId><versioning>
            <latest>1.0</latest><release>1.0</release><versions><version>1.0</version></versions>
            </versioning></metadata>
        """)
        write(base + '/1.0/' + artifact + '-1.0.pom', """
            <project><modelVersion>4.0.0</modelVersion><groupId>${group}</groupId>
            <artifactId>${artifact}</artifactId><version>1.0</version>
            <properties>${name ? '<module.name>' + name + '</module.name>' : ''}</properties>
            <dependencies><dependency><groupId>absent</groupId><artifactId>dependency</artifactId>
            <version>1</version></dependency></dependencies></project>
        """)
    }

    private String marker(String publication = 'mavenJava') {
        pomProperty('module.name', publication)
    }

    private String pomProperty(String name, String publication = 'mavenJava') {
        def document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(file('build/publications/' + publication + '/pom-default.xml'))
        def values = document.getElementsByTagName(name)
        values.length == 0 ? null : values.item(0).textContent
    }

    private static HttpServer errorRepository(int status, List requests) {
        def server = HttpServer.create(new InetSocketAddress('localhost', 0), 0)
        server.createContext('/') { exchange ->
            requests.add(exchange.requestURI.path)
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()
        server
    }

    private void replaceRepository(HttpServer server) {
        def settings = file('settings.gradle')
        settings.text = settings.text.replace("uri('repo')", "uri('http://localhost:${server.address.port}'); allowInsecureProtocol = true")
    }

    private def failing(String... tasks) {
        GradleRunner.create().withProjectDir(directory).withPluginClasspath()
            .withArguments((tasks.toList() + ['--configuration-cache', '--configuration-cache-problems=fail',
                '-Dorg.gradle.unsafe.isolated-projects=true', '--no-watch-fs',
                "-Dorg.gradle.java.home=${System.getProperty('java.home')}", '--max-workers=2', '--stacktrace'])
                .collect { it.toString() })
            .buildAndFail()
    }
}
