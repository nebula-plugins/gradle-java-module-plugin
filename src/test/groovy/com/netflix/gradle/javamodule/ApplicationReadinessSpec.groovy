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

@NullMarked
class ApplicationReadinessSpec extends PluginFixture {
    def 'unnamed runtime grants keep an unready application on the classpath [launch: #launch]'() {
        given:
        application()
        append('build.gradle', '''
            application.applicationDefaultJvmArgs = ['--add-opens', 'java.base/java.lang=ALL-UNNAMED']
        ''')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) throws Exception {
                    String.class.getDeclaredField("value").setAccessible(true);
                    System.out.println("application-module=" + Main.class.getModule().getName());
                }
            }
        ''')

        when:
        def output = launch == 'run' ? run(':run').output : installedApplication()

        then:
        output.contains('application-module=null')
        file('build/reports/java-module/main.txt').text.contains('application.applicationDefaultJvmArgs')
        !file('build/classes/java/main/module-info.class').exists()

        where:
        launch << ['run', 'installed script']
    }

    def 'application launch mode follows descriptor readiness without cleaning: #scenario'() {
        given:
        application()
        append('build.gradle', blocker)
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) {
                    System.out.println("application-module=" + Main.class.getModule().getName());
                }
            }
        ''')
        if (blocker.contains('Legacy.java')) {
            write('src/main/java/Legacy.java', 'public class Legacy {}')
        }

        when:
        def ready = run(':run', ':installDist', '--build-cache')

        then:
        ready.output.contains('application-module=com.example.library')
        installedOutput().contains('application-module=com.example.library')
        file('build/classes/java/main/module-info.class').isFile()

        when:
        def blocked = run(':run', ':installDist', '--build-cache', '-Punready')

        then:
        blocked.output.contains('application-module=null')
        installedOutput().contains('application-module=null')
        !file('build/classes/java/main/module-info.class').exists()

        when:
        def replay = run(':run', ':installDist', '--build-cache', '-Punready')

        then:
        replay.output.contains('Configuration cache entry reused')
        replay.output.contains('application-module=null')
        replay.task(':startScripts').outcome == TaskOutcome.UP_TO_DATE

        when:
        def recovered = run(':run', ':installDist', '--build-cache')

        then:
        recovered.output.contains('application-module=com.example.library')
        installedOutput().contains('application-module=com.example.library')
        file('build/classes/java/main/module-info.class').isFile()

        when:
        def restored = run('clean', ':run', ':installDist', '--build-cache')

        then:
        restored.task(':compileJava').outcome == TaskOutcome.FROM_CACHE
        restored.output.contains('application-module=com.example.library')
        installedOutput().contains('application-module=com.example.library')

        where:
        scenario                | blocker
        'application arguments' | """
            if (providers.gradleProperty('unready').isPresent()) {
                application.applicationDefaultJvmArgs = ['--add-opens', 'java.base/java.lang=ALL-UNNAMED']
            }
        """
        'source-set grants'     | """
            apply plugin: 'com.netflix.nebula.java-access'
            if (providers.gradleProperty('unready').isPresent()) {
                sourceSets.main.javaAccess.opens('java.base', 'java.lang', 'ALL-UNNAMED')
            }
        """
        'compiler inference'    | """
            tasks.named('compileJava') {
                modularity.inferModulePath = providers.gradleProperty('unready').map { false }.orElse(true)
            }
        """
        'unnamed package'       | """
            if (!providers.gradleProperty('unready').isPresent()) {
                sourceSets.main.java.exclude('Legacy.java')
            }
        """
    }

    def 'an explicitly selected dependency module is not gated by the project readiness'() {
        given:
        application()
        append('settings.gradle', "\ninclude 'entry'\n")
        write('entry/build.gradle', "plugins { id 'java-library' }")
        write('entry/src/main/java/module-info.java', 'module other.entry {}')
        write('entry/src/main/java/entry/Main.java', '''
            package entry;
            public class Main {
                public static void main(String[] args) {
                    System.out.println("application-module=" + Main.class.getModule().getName());
                }
            }
        ''')
        write('src/main/java/library/Library.java', 'package library; public class Library {}')
        append('build.gradle', '''
            tasks.named('compileJava') { modularity.inferModulePath = false }
            dependencies { runtimeOnly project(':entry') }
            application {
                mainModule = 'other.entry'
                mainClass = 'entry.Main'
            }
        ''')

        expect:
        run(':run', ':installDist').output.contains('application-module=other.entry')
        installedOutput().contains('application-module=other.entry')
        !file('build/classes/java/main/module-info.class').exists()
        run(':run', ':installDist').output.contains('Configuration cache entry reused')
    }

    def 'disabling application inference preserves classpath launch with an existing descriptor'() {
        given:
        application()
        append('build.gradle', '\njava.modularity.inferModulePath = false\n')
        write('src/main/java/module-info.java', 'module com.example.library {}')
        write('src/main/java/sample/Main.java', '''
            package sample;
            public class Main {
                public static void main(String[] args) {
                    System.out.println("application-module=" + Main.class.getModule().getName());
                }
            }
        ''')

        expect:
        run(':run', ':installDist').output.contains('application-module=null')
        installedOutput().contains('application-module=null')
        file('build/classes/java/main/module-info.class').isFile()
    }

    private void application() {
        write('settings.gradle', "rootProject.name = 'library'")
        write('build.gradle', '''
            plugins {
                id 'application'
                id 'com.netflix.nebula.java-module'
            }
            group = 'com.example'
            version = '1.0'
            application.mainClass = 'sample.Main'
            assert application.mainModule.get() == 'com.example.library'
        ''')
    }

    private String installedApplication() {
        run(':installDist')
        installedOutput()
    }

    private String installedOutput() {
        def command = new ProcessBuilder(file('build/install/library/bin/library').absolutePath).redirectErrorStream(true)
        command.environment().put('JAVA_HOME', System.getProperty('java.home'))
        def process = command.start()
        def output = process.inputStream.text
        assert process.waitFor() == 0: output
        output
    }
}
