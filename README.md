# Gradle Java Module Plugin

Generates `module-info.java` from Gradle dependencies, packages and service providers to ease migration from the classpath to Java modules.

This plugin is under development and has not been released.

## Features

- Module descriptors generated from existing Gradle dependency declarations and compiled with project sources
- Automatic module names for projects and dependencies that do not have a descriptor
- Module access configured once for compilation, tests and applications
- Maven publication checks to prevent a released module from losing its descriptor

## Applying the Plugin

<details>
<summary>Groovy DSL</summary>

```groovy
plugins {
    id 'java-library'
    id 'com.netflix.nebula.java-module' version '<version>'
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
plugins {
    `java-library`
    id("com.netflix.nebula.java-module") version "<version>"
}
```

</details>

## Configuring the Plugin

### Module Names

Module names combine the project group and name. For example, `com.example:library` becomes `com.example.library`, and `com.netflix.spectator:spectator-ext-jvm` becomes `com.netflix.spectator.ext.jvm`.

With an empty group, the project name is used: `demo-app` becomes `demo.app`.

### Module Dependencies

Direct Gradle dependencies become module requirements:

| Dependency declaration | Generated requirement |
| --- | --- |
| `implementation` | `requires` |
| `api` | `requires transitive` |
| `compileOnly` | `requires static` |
| `compileOnlyApi` | `requires static transitive` |

Declare JDK module dependencies with `requires`:

<details>
<summary>Groovy DSL</summary>

```groovy
java {
    modularity {
        descriptor {
            requires('java.sql')
            requires('java.compiler') {
                staticPhase = true
                transitive = true
            }
        }
    }
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            requires("java.sql")
            requires("java.compiler") {
                staticPhase = true
                transitive = true
            }
        }
    }
}
```

</details>

### Exported Packages

All source packages are exported by default. To export only specific packages, disable automatic exports and declare the packages to export:

<details>
<summary>Groovy DSL</summary>

```groovy
tasks.withType(com.netflix.gradle.javamodule.GenerateModuleInfo).configureEach {
    inferExports = false
}

java {
    modularity {
        descriptor {
            exports('com.example.api')
            exports('com.example.spi') {
                targets.add('com.example.framework')
            }
        }
    }
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
tasks.withType<com.netflix.gradle.javamodule.GenerateModuleInfo>().configureEach {
    inferExports = false
}

java {
    modularity {
        descriptor {
            exports("com.example.api")
            exports("com.example.spi") {
                targets.add("com.example.framework")
            }
        }
    }
}
```

</details>

### Reflection

Open packages for reflection with `opens`:

<details>
<summary>Groovy DSL</summary>

```groovy
java {
    modularity {
        descriptor {
            opens('com.example.internal') {
                targets.add('com.example.framework')
            }
        }
    }
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            opens("com.example.internal") {
                targets.add("com.example.framework")
            }
        }
    }
}
```

</details>

Omit `targets` to open the package to all modules, or set `open = true` in the descriptor block to open every package.

### Services

Service providers are included automatically from `META-INF/services`. Declare service uses and additional providers in the descriptor:

<details>
<summary>Groovy DSL</summary>

```groovy
java {
    modularity {
        descriptor {
            uses('com.example.spi.Transport')
            provides('com.example.spi.Transport') {
                providers.add('com.example.internal.DefaultTransport')
            }
        }
    }
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            uses("com.example.spi.Transport")
            provides("com.example.spi.Transport") {
                providers.add("com.example.internal.DefaultTransport")
            }
        }
    }
}
```

</details>

An explicit provider declaration replaces the service's inferred providers. To use only explicit provider declarations:

<details>
<summary>Groovy DSL</summary>

```groovy
tasks.withType(com.netflix.gradle.javamodule.GenerateModuleInfo).configureEach {
    inferProvides = false
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
tasks.withType<com.netflix.gradle.javamodule.GenerateModuleInfo>().configureEach {
    inferProvides = false
}
```

</details>

### Checked-in Descriptors

Projects with an existing `module-info.java` compile it as supplied. To create or update a checked-in descriptor from the Gradle configuration:

```sh
./gradlew updateModuleInfo
```

If dependencies prevent module generation, the task fails and leaves the file unchanged.

## Migrating to Modules

The plugin generates a descriptor when the project's dependencies can be used together on the module path. Split packages, conflicting module names and access options targeting `ALL-UNNAMED` keep the project on the classpath. See `build/reports/java-module/main.txt` for details.

Java 8 projects use automatic module names and continue compiling for Java 8.

To keep a project on the classpath:

<details>
<summary>Groovy DSL</summary>

```groovy
java {
    modularity.inferModulePath = false
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity.inferModulePath = false
}
```

</details>

With the application plugin, `mainModule` defaults to the generated module name. `run` and generated start scripts use the classpath until a compiled descriptor is available.

## Automatic Module Names

The plugin adds `Automatic-Module-Name` to project JARs and dependencies using the group and name convention above. Existing module names are preserved.

Dependency transforms update local copies, leaving repository artifacts unchanged. Signatures are removed from signed JARs when adding a module name.

## Maven Publishing

When publishing a module with `maven-publish`, the plugin records its name in the POM's `module.name` property. Later builds check the previous release using the project's dependency-resolution repositories. Once a release includes a descriptor, later builds fail if one can no longer be generated.

## Module Access

Configure access for a source set with `javaAccess`:

<details>
<summary>Groovy DSL</summary>

```groovy
sourceSets {
    main {
        javaAccess {
            exports('java.base', 'jdk.internal.misc', 'com.example.library')
            opens('java.base', 'java.lang', 'com.example.library')
            nativeAccess('com.example.library')
            finalFieldMutation('com.example.library')
        }
    }
}
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
sourceSets {
    main {
        javaAccess {
            exports("java.base", "jdk.internal.misc", "com.example.library")
            opens("java.base", "java.lang", "com.example.library")
            nativeAccess("com.example.library")
            finalFieldMutation("com.example.library")
        }
    }
}
```

</details>

`exports` and `opens` name the source module, package and recipient module. Native access and final-field mutation name the recipient.

The plugin adds the appropriate compiler and JVM arguments to compilation, tests and Java execution. The application plugin also includes the main source set's options in generated start scripts. Use a JDK that supports the requested options.

Libraries include their access requirements when published. Applications must grant the access required by their dependencies through `javaAccess` or equivalent JVM arguments. Missing access fails modular tests, Java execution or start-script generation, with an error identifying the dependency and required options.

### Additional Tasks

Apply a source set's access configuration to additional tasks with `applyTo`:

<details>
<summary>Groovy DSL</summary>

```groovy
def access = sourceSets.main.javaAccess

access.applyTo(tasks.withType(JavaExec))
access.applyTo(tasks.withType(Test))
access.applyTo(tasks.withType(JavaCompile))
```

</details>

<details>
<summary>Kotlin DSL</summary>

```kotlin
val access = sourceSets.main.get().javaAccess

access.applyTo(tasks.withType<JavaExec>())
access.applyTo(tasks.withType<Test>())
access.applyTo(tasks.withType<JavaCompile>())
```

</details>

`applyTo` also accepts individual tasks, including `CreateStartScripts`, compiler options and the application extension. Existing arguments are retained. For application or start-script defaults, assign custom defaults before calling `applyTo`.
