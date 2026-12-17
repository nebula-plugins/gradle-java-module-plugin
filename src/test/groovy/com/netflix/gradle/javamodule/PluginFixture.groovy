/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.jspecify.annotations.NullMarked
import spock.lang.Specification
import spock.lang.TempDir

import java.lang.module.ModuleDescriptor
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

@NullMarked
abstract class PluginFixture extends Specification {
    @TempDir File directory

    protected void javaProject(String prefix = '') {
        if (!prefix) {
            write('settings.gradle', "rootProject.name = 'library'")
        }
        write(prefix + 'build.gradle', '''
            plugins {
                id 'java-library'
                id 'com.netflix.nebula.java-module'
            }
            group = 'com.example'
            version = '1.0'
        ''')
    }

    protected BuildResult run(String... tasks) {
        GradleRunner.create()
            .withProjectDir(directory)
            .withPluginClasspath()
            .withArguments((tasks.toList() + [
                '--configuration-cache', '--configuration-cache-problems=fail',
                '-Dorg.gradle.unsafe.isolated-projects=true', '--no-watch-fs',
                "-Dorg.gradle.java.home=${System.getProperty('java.home')}",
                '--stacktrace', '--max-workers=2'
            ]).collect { it.toString() })
            .build()
    }

    protected ModuleDescriptor compiledDescriptor() {
        def explicit = file('build/classes/java/main/module-info.class')
        def descriptor = explicit.isFile() ? explicit : file('build/classes/module-info/module-info.class')
        descriptor.withInputStream { ModuleDescriptor.read(it) }
    }

    protected File file(String path) {
        new File(directory, path)
    }

    protected void write(String path, String content) {
        def target = file(path)
        target.parentFile.mkdirs()
        target.text = content.stripIndent()
    }

    protected void append(String path, String content) {
        file(path).append(content.stripIndent())
    }

    protected File module(String name, String version, String moduleName) {
        def base = "repo/fixture/${name}/${version}/${name}-${version}"
        write(base + '.pom', """
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
            <artifactId>${name}</artifactId><version>${version}</version></project>
        """)
        def manifest = new Manifest()
        manifest.mainAttributes.put(Attributes.Name.MANIFEST_VERSION, '1.0')
        manifest.mainAttributes.putValue('Automatic-Module-Name', moduleName)
        def target = file(base + '.jar')
        new JarOutputStream(new FileOutputStream(target), manifest).withCloseable { jar ->
            def marker = new JarEntry('version.txt')
            marker.time = 0
            jar.putNextEntry(marker)
            jar.write(version.getBytes('UTF-8'))
            jar.closeEntry()
        }
        target
    }
}
