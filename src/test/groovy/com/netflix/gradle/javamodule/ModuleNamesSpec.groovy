/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule

import org.jspecify.annotations.NullMarked
import spock.lang.Specification

import java.nio.file.Path

@NullMarked
class ModuleNamesSpec extends Specification {
    def 'repository path conventions supply coordinates without guessing unknown layouts'() {
        expect:
        ModuleNames.fromArtifactPath(Path.of(path)) == expected

        where:
        path                                                                                                                 | expected
        '/home/user/.gradle/caches/modules-2/files-2.1/com.netflix.spectator/spectator-ext-jvm/1.0/hash/spectator-ext-jvm-1.0.jar' | 'com.netflix.spectator.ext.jvm'
        '/custom/cache/modules-2/files-2.1/org.ow2.asm/asm/9.0/hash/asm-9.0-tests.jar'                                            | 'org.ow2.asm'
        '/home/user/.m2/repository/javax/annotation/jsr-275/1.0/jsr-275-1.0.jar'                                                 | 'javax.annotation.jsr275'
        '/home/user/.m2/repository/fixture/dependency/1.0/dependency-1.0.jar'                                                   | 'fixture.dependency'
        '/home/user/downloads/dependency-1.0.jar'                                                                             | null
        '/repo/com/example/dependency/1.0/dependency-1.0.jar'                                                                  | null
        '/somewhere/com.example/dependency/1.0/hash/dependency-1.0.jar'                                                        | null
        'dependency.jar'                                                                                                    | null
    }

    def 'coordinate names normalize punctuation numeric suffixes and namespace overlap'() {
        expect:
        ModuleNames.fromCoordinates(group, artifact) == expected

        where:
        group                    | artifact             | expected
        'com.example'            | 'library'            | 'com.example.library'
        'com.netflix.spectator'   | 'spectator-ext-jvm'   | 'com.netflix.spectator.ext.jvm'
        'org.ow2.asm'             | 'asm'                | 'org.ow2.asm'
        'javax.annotation'       | 'jsr-275'            | 'javax.annotation.jsr275'
        'org.apache.commons'     | 'commons-lang3'      | 'org.apache.commons.lang3'
        'com.example'            | 'com-example-api'    | 'com.example.api'
        'org.example'            | 'foo_bar'            | 'org.example.foo.bar'
        '.org..example.'         | '-demo--api-'        | 'org.example.demo.api'
        ''                       | 'demo-app'           | 'demo.app'
    }
}
