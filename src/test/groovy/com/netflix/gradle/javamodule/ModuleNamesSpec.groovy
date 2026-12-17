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

@NullMarked
class ModuleNamesSpec extends Specification {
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
        ''                       | 'app'                | 'app'
    }
}
