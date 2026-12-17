# Gradle Java Module Plugin

Generates `module-info.java` from Gradle dependencies, packages and service providers to ease migration from the classpath to Java modules.

## Features

- Module descriptors generated from existing Gradle dependency declarations
- System module requirements inferred from compiled classes, including generated sources and other JVM languages
- Automatic module names for projects that do not have a descriptor
- Named modules can use existing classpath dependencies without repackaging them
- White-box tests run in the production module, preserving package-private access
- Module access configured once for compilation, tests and applications
- Maven publication checks to prevent a released module from losing its descriptor

## Applying the Plugin

```groovy
plugins {
    id 'java-library'
    id 'com.netflix.nebula.java-module' version '0.1.0'
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
plugins {
    `java-library`
    id("com.netflix.nebula.java-module") version "0.1.0"
}
```

</details>

## Configuring the Plugin

### Module Names

Module names combine the project group and name. For example, `com.example:library` becomes `com.example.library`, and `com.netflix.spectator:spectator-ext-jvm` becomes `com.netflix.spectator.ext.jvm`.

Without a group, the project name is used: `demo-app` becomes `demo.app`, and `app` stays `app`. A module name can be a single Java identifier.

### Module Dependencies

Direct dependencies with a descriptor or `Automatic-Module-Name` become module requirements:

| Dependency declaration | Generated requirement |
| --- | --- |
| `implementation` | `requires` |
| `api` | `requires transitive` |
| `compileOnly` | `requires static` |
| `compileOnlyApi` | `requires static transitive` |

The `java` plugin provides `implementation`, `compileOnly` and `runtimeOnly`; `java-library` adds `api` and `compileOnlyApi`. Named runtime-only dependencies are validated and included in runtime module roots, without adding requirements to the descriptor.

Other dependencies stay on the classpath. When the classpath is nonempty, the plugin supplies read grants so named modules can use them, without requiring those dependencies to become modules first. Split packages among named dependencies still prevent descriptor generation.

System module requirements are inferred from the project's compiled classes. Use `requires` to add a requirement or configure its modifiers:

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

All compiled packages are exported by default. Declaring exports limits them to the specified packages:

```groovy
java {
    modularity {
        descriptor {
            exports('com.example.api')
            exports('com.example.spi') {
                to('com.example.framework')
            }
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            exports("com.example.api")
            exports("com.example.spi") {
                to("com.example.framework")
            }
        }
    }
}
```

</details>

### Reflection

Open packages for reflection with `opens`:

```groovy
java {
    modularity {
        descriptor {
            opens('com.example.internal') {
                to('com.example.framework')
            }
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        descriptor {
            opens("com.example.internal") {
                to("com.example.framework")
            }
        }
    }
}
```

</details>

Omit `to(...)` to open the package to all modules, or set `open = true` in the descriptor block to open every package.

### Services

Service providers are included automatically from `META-INF/services`. Use `provides` to add providers alongside those in the service files.

Declare services the project loads with `uses`, including services loaded through reflection or helper libraries:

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

### Checked-in Descriptors

Projects with an existing `module-info.java` compile it as supplied. To create or update a checked-in descriptor from the Gradle configuration:

```sh
./gradlew updateModuleInfo
```

The project's sources, including an existing descriptor, must compile before updating. If compilation or module generation fails, the descriptor is left unchanged.

### Tests

Tests run in the same module as the production classes, preserving package-private access. The module is open for reflection during testing, and test-only dependencies stay on the classpath. The published descriptor is unchanged.

This applies to the default test suite and additional JVM test suites that consume the project's outputs. Tests continue on the classpath when the production module is not ready. Checked-in test descriptors are used unchanged.

## Migrating to Modules

The plugin generates a descriptor when the project's named dependencies can be used together on both the compile and runtime module paths. Missing required modules, split packages, conflicting module names and access options targeting `ALL-UNNAMED` keep the project on the classpath. See `build/reports/java-module/main.txt` for details.

Java 8 projects use automatic module names and continue compiling for Java 8.

To keep a project on the classpath:

```groovy
java {
    modularity.inferModulePath = false
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity.inferModulePath = false
}
```

</details>

With the application plugin, `mainModule` defaults to the generated module name. `run` and generated start scripts use the classpath until a compiled descriptor is available.

Modular tests, Java execution and start scripts add the modules on their module path with `--add-modules`. This makes runtime dependencies available even when an automatic module cannot declare that it needs them. These additional roots do not change the generated descriptor.

## Automatic Module Names

The plugin adds `Automatic-Module-Name` to project JARs using the group and name convention above. Existing module names are preserved.

When a dependency's descriptor requires a filename-derived module name, the plugin adds that name to the corresponding dependency JAR so Gradle puts it on the module path. Other unnamed dependencies stay on the classpath.

Use `automaticModuleNames` to correct dependency JARs for selected versions:

```groovy
java {
    modularity {
        automaticModuleNames {
            add('example:legacy-library:[1.0,2.0)')
            strip('example:split-library:[1.0,2.0)')
        }
    }
}
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
java {
    modularity {
        automaticModuleNames {
            add("example:legacy-library:[1.0,2.0)")
            strip("example:split-library:[1.0,2.0)")
        }
    }
}
```

</details>

Declarations use Gradle's `group:name:version` notation with an exact version, range or dynamic selector such as `1.+`.

`add` records the JDK's filename-derived automatic module name in the manifest, allowing Gradle to put the dependency on the module path. An existing automatic module name is preserved. `strip` removes the name so the dependency stays on the classpath, taking precedence over inferred names.

JARs containing explicit module descriptors are always unchanged, including multi-release JARs. Changing a manifest removes cryptographic signatures; other manifest sections, classes and resources are preserved, and the original dependency JAR is not modified.

These rules apply to regular dependency variants. Gradle's explicit classifier selections bypass the variant metadata used to select these corrections.

If Gradle starts module-name analysis before a project dependency's JAR has been built, add its producer dependencies to the affected task:

```groovy
tasks.named('compileJava',
    java.modularity.automaticModuleNames.configureTask(configurations.compileClasspath))
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
tasks.named("compileJava",
    java.modularity.automaticModuleNames.configureTask(configurations.compileClasspath.get()))
```

</details>

## Maven Publishing

When publishing a module with `maven-publish`, the plugin records its name in the POM's `module.name` property. Later builds check the previous release using the project's dependency-resolution repositories. Once a release includes a descriptor, later builds fail if one can no longer be generated.

## Module Access

Configure access for a source set with `javaAccess`:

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

Apply a source set's access configuration with `configureAccess`:

```groovy
def access = sourceSets.main.javaAccess

tasks.withType(JavaExec).configureEach(access.configureAccess)
tasks.withType(Test).configureEach(access.configureAccess)
tasks.withType(JavaCompile).configureEach(access.configureAccess)
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
val access = sourceSets.main.get().javaAccess

tasks.withType<JavaExec>().configureEach(access.configureAccess)
tasks.withType<Test>().configureEach(access.configureAccess)
tasks.withType<JavaCompile>().configureEach(access.configureAccess)
```

</details>

`configureAccess` also supports `CreateStartScripts`. Existing arguments are retained; assign custom start-script defaults before applying the access action.

Configure module roots and classpath read grants through `java.modularity`:

```groovy
tasks.withType(JavaExec).configureEach(java.modularity.configureArguments)
```

<details>
<summary>Kotlin DSL</summary>

```kotlin
tasks.withType<JavaExec>().configureEach(java.modularity.configureArguments)
```

</details>

`configureArguments` supports `JavaCompile`, `JavaExec`, `Test` and `CreateStartScripts`. The plugin already applies it to those task types; applying it again does not duplicate the arguments.

Generated start scripts include the read grants. When launching a module outside these conventions, supply `--add-reads=<module>=ALL-UNNAMED` for each explicit module that needs classpath access.
