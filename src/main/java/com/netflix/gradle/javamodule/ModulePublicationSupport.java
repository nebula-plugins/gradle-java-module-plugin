/*
 * Copyright 2026 Netflix, Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.netflix.gradle.javamodule;

import com.netflix.gradle.internal.JavaModuleIdentity;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.PublishingExtension;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.publish.maven.tasks.GenerateMavenPom;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.internal.resolve.ModuleVersionNotFoundException;
import org.jspecify.annotations.Nullable;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

final class ModulePublicationSupport {
    private static final String MODULE_NAME = "module.name";

    private ModulePublicationSupport() {}

    static void configure(Project project, SourceSet main, TaskProvider<JavaCompile> compile,
            TaskProvider<GenerateModuleInfo> generate) {
        var providers = project.getProviders();
        var required = project.getObjects().listProperty(Boolean.class).convention(List.of());
        generate.configure(task -> task.getFailOnUnready().convention(required.map(values -> values.contains(true))));
        var jar = project.getTasks().named(main.getJarTaskName(), Jar.class).flatMap(Jar::getArchiveFile);
        var javaVersion = compile.flatMap(JavaCompile::getJavaCompiler)
                .map(compiler -> compiler.getMetadata().getLanguageVersion().asInt());
        var publications = project.getExtensions().getByType(PublishingExtension.class).getPublications();
        // Publication declarations must contribute even when registered lazily; this does not realize tasks.
        publications.withType(MavenPublication.class).all(publication -> {
            var publishesMain = providers.provider(() -> publication.getArtifacts().stream().anyMatch(artifact ->
                    (artifact.getClassifier() == null || artifact.getClassifier().isEmpty())
                            && artifact.getExtension().equals("jar")
                            && artifact.getFile().equals(jar.get().getAsFile())));
            var coordinates = providers.provider(() -> publication.getGroupId() + ":" + publication.getArtifactId());
            var previous = previousName(project, coordinates);
            required.add(publishesMain.flatMap(relevant -> relevant
                    ? previous.map(name -> true).orElse(false) : providers.provider(() -> false)));
            var archives = publishesMain.flatMap(relevant -> relevant
                    ? jar.map(file -> List.of(file.getAsFile())) : providers.provider(() -> List.<File>of()));
            // GenerateMavenPom snapshots its property map before producers run; XML actions execute when writing.
            publication.getPom().withXml(xml -> {
                var files = archives.get();
                if (!files.isEmpty()) {
                    var name = JavaModuleIdentity.explicitName(files.get(0), javaVersion.get());
                    writeMarker(xml.asElement(), name.orElse(null));
                }
            });
            String taskName = "generatePomFileFor" + Character.toUpperCase(publication.getName().charAt(0))
                    + publication.getName().substring(1) + "Publication";
            project.getTasks().named(taskName, GenerateMavenPom.class).configure(task ->
                    task.getInputs().files(archives).withPropertyName("moduleArtifact").withPathSensitivity(PathSensitivity.NONE));
        });
    }

    private static Provider<String> previousName(Project project, Provider<String> coordinates) {
        var providers = project.getProviders();
        var dependencies = project.getDependencies();
        var poms = project.getConfigurations().detachedConfiguration();
        poms.setTransitive(false);
        poms.getDependencies().addLater(coordinates.map(value -> dependencies.create(value + ":latest.release@pom")));
        var files = poms.getElements();
        return poms.getIncoming().getResolutionResult().getRootComponent().flatMap(root -> {
            for (var dependency : root.getDependencies()) {
                if (dependency instanceof UnresolvedDependencyResult unresolved) {
                    if (unresolved.getFailure() instanceof ModuleVersionNotFoundException) {
                        return providers.provider(() -> null);
                    }
                    throw new GradleException("Could not resolve previous publication metadata for "
                            + unresolved.getAttempted().getDisplayName(), unresolved.getFailure());
                }
            }
            return files.map(entries -> readMarker(entries.iterator().next().getAsFile()));
        });
    }

    private static @Nullable String readMarker(File pom) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var root = factory.newDocumentBuilder().parse(pom).getDocumentElement();
            var properties = child(root, "properties");
            var marker = properties == null ? null : child(properties, MODULE_NAME);
            var name = marker == null ? "" : marker.getTextContent().strip();
            return name.isEmpty() ? null : name;
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read module marker from " + pom, failure);
        } catch (ParserConfigurationException | SAXException failure) {
            throw new GradleException("Cannot read module marker from " + pom, failure);
        }
    }

    private static void writeMarker(Element root, @Nullable String name) {
        var properties = child(root, "properties");
        if (properties == null) {
            if (name == null) {
                return;
            }
            properties = element(root, "properties");
            root.appendChild(properties);
        }
        var marker = child(properties, MODULE_NAME);
        if (name == null) {
            if (marker != null) {
                properties.removeChild(marker);
            }
        } else {
            if (marker == null) {
                marker = element(root, MODULE_NAME);
                properties.appendChild(marker);
            }
            marker.setTextContent(name);
        }
    }

    private static Element element(Element root, String name) {
        var document = root.getOwnerDocument();
        return root.getNamespaceURI() == null ? document.createElement(name)
                : document.createElementNS(root.getNamespaceURI(), name);
    }

    private static @Nullable Element child(Element parent, String name) {
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element
                    && name.equals(element.getLocalName() == null ? element.getTagName() : element.getLocalName())) {
                return element;
            }
        }
        return null;
    }
}
