/*
 * DBeaver - Universal Database Manager
 * Copyright (C) 2010-2026 DBeaver Corp and others
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jkiss.tools.rcplaunchconfig.maven.processors;

import com.dbeaver.osgi.dependency.processing.ConfigurationConstants;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelProblemCollector;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.profile.DefaultProfileActivationContext;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.repository.NoLocalRepositoryManagerException;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.util.version.GenericVersionScheme;
import org.eclipse.aether.version.InvalidVersionSpecificationException;
import org.eclipse.aether.version.VersionConstraint;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.tools.rcplaunchconfig.maven.download.MavenArtifactDownloader;
import org.jkiss.tools.rcplaunchconfig.maven.model.MavenDependency;
import org.jkiss.tools.rcplaunchconfig.maven.registry.MavenLocalArtifactRegistry;
import org.jkiss.utils.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

public class MavenPomProcessor {
    private static final Logger log = LoggerFactory.getLogger(MavenPomProcessor.class);
    private static final String PARENT_TAG = "parent";
    private static final String RELATIVE_PATH_TAG = "relativePath";
    private static final Map<Path, Document> pomDocuments = new ConcurrentHashMap<>();
    private static final Map<Path, List<MavenDependency>> dependencyCache = new ConcurrentHashMap<>();
    private static final Set<Path> collectedArtifacts = ConcurrentHashMap.newKeySet();
    private static final Map<Path, LongAdder> pomOpens = new ConcurrentHashMap<>();
    private static volatile boolean generationActive;

    public static void startGeneration() {
        pomDocuments.clear();
        dependencyCache.clear();
        collectedArtifacts.clear();
        pomOpens.clear();
        generationActive = true;
    }

    public static void finishGeneration() {
        generationActive = false;
        pomOpens.entrySet().stream()
            .sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
            .forEach(entry -> log.debug("POM opens: {} {}", entry.getValue().sum(), entry.getKey()));
        log.info("POM files opened: {}, total opens: {}", pomOpens.size(),
            pomOpens.values().stream().mapToLong(LongAdder::sum).sum());
        pomDocuments.clear();
        dependencyCache.clear();
        collectedArtifacts.clear();
        pomOpens.clear();
    }

    static long getPomOpenCount(@NotNull Path pomPath) {
        LongAdder count = pomOpens.get(pomPath.toAbsolutePath().normalize());
        return count == null ? 0 : count.sum();
    }

    /** Expand selected repository roots before the workspace resolves its explicit Maven module paths. */
    public static void expandModuleRoots(@NotNull Properties settings, @NotNull Path projectsFolder) throws IOException {
        String roots = settings.getProperty("mavenModuleRoots");
        if (roots == null || roots.isBlank()) {
            return;
        }
        Set<String> modules = new TreeSet<>();
        for (String root : roots.split(";")) {
            Path directory = projectsFolder.resolve(root.trim()).normalize();
            if (root.isBlank() || !Files.isDirectory(directory)) {
                continue;
            }
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                @NotNull
                public FileVisitResult preVisitDirectory(@NotNull Path dir, @NotNull BasicFileAttributes attributes) throws IOException {
                    String name = dir.getFileName().toString();
                    if (!dir.equals(directory) && (name.startsWith(".") || name.equals("target") || name.equals("node_modules")
                        || name.equals("src") && Files.isRegularFile(dir.getParent().resolve("pom.xml")))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path pom = dir.resolve("pom.xml");
                    if (Files.isRegularFile(pom) && !isAggregator(pom)) {
                        modules.add(projectsFolder.relativize(dir).toString());
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        if (!modules.isEmpty()) {
            String explicit = (String) settings.get(ConfigurationConstants.MAVEN_MODULES);
            if (explicit != null) {
                Arrays.stream(explicit.split(";")).map(String::trim).filter(path -> !path.isEmpty()).forEach(modules::add);
            }
            settings.put(ConfigurationConstants.MAVEN_MODULES, String.join(";", modules));
        }
    }

    private static boolean isAggregator(@NotNull Path pom) throws IOException {
        try {
            Element project = parseDocument(pom).getDocumentElement();
            return getDirectChild(project, "modules") != null;
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Error reading " + pom, e);
        }
    }

    /**
     * Processes the pom.xml in the current directory.
     * <p>
     * If pom.xml exists, this method extracts the project's groupId, artifactId, version,
     * and adds the main artifact (ignoring any dependencies) to the MavenLocalArtifactRegistry.
     * This includes "eclipse-plugin" artifacts, which can also be used as Maven dependencies.
     * Returns false if the POM is missing or an error occurs.
     * </p>
     *
     * @return true if the artifact was processed and added, false otherwise.
     */
    public static boolean collectArtifacts(@Nullable Path mavenPath) {
        if (mavenPath == null) {
            return false;
        }
        Path pomPath = mavenPath.resolve("pom.xml");
        if (generationActive && collectedArtifacts.contains(pomPath.toAbsolutePath().normalize())) {
            return true;
        }
        if (!Files.exists(pomPath)) {
            log.info("pom.xml not found in the current directory.");
            return false;
        }

        try {
            // Parse the pom.xml file.
            Document doc = parseDocument(pomPath);

            // Extract main artifact details.
            String groupId = getTagValue(doc, "groupId");
            // Fallback: if groupId is not defined on the project, check the parent.
            String artifactId = getTagValue(doc, "artifactId");
            String version = getTagValue(doc, "version");
            if (groupId == null || groupId.isEmpty()) {
                NodeList parentNodes = doc.getElementsByTagName(PARENT_TAG);
                if (parentNodes != null && parentNodes.getLength() > 0) {
                    Element parentElement = (Element) parentNodes.item(0);
                    groupId = getTagValue(parentElement, "groupId");
                }
            }
            if (version == null || version.isEmpty()) {
                NodeList parentNodes = doc.getElementsByTagName(PARENT_TAG);
                if (parentNodes != null && parentNodes.getLength() > 0) {
                    Element parentElement = (Element) parentNodes.item(0);
                    version = getTagValue(parentElement, "version");
                }
            }
            MavenDependency artifact = new MavenDependency(groupId, artifactId, version, List.of());
            MavenLocalArtifactRegistry.INSTANCE.addProvidedDependency(artifact, mavenPath);
            if (generationActive) {
                collectedArtifacts.add(pomPath.toAbsolutePath().normalize());
            }

            return true;
        } catch (Exception e) {
            log.error("Error processing pom.xml", e);
            return false;
        }
    }

    /**
     * Processes the pom.xml file at the specified path and extracts its dependencies.
     *
     * @param path the path to the directory containing the pom.xml file.
     * @return a list of MavenDependency objects representing the dependencies found in the pom.xml.
     */
    @NotNull
    public static List<MavenDependency> processDependencies(@NotNull Path path) {
        if (generationActive) {
            return dependencyCache.computeIfAbsent(path.toAbsolutePath().normalize(), MavenPomProcessor::parseDependencies);
        }
        return parseDependencies(path);
    }

    /**
     * Resolves the compiler release/source using local parent POMs and child property overrides.
     * Returns null when no language level is configured, so IDEA can inherit its project default.
     */
    @Nullable
    public static String getJavaLanguageLevel(@NotNull Path path) throws IOException {
        List<Model> hierarchy = new ArrayList<>();
        CompilerModelFactory factory = new CompilerModelFactory();
        Set<Path> visited = new HashSet<>();
        Path pom = path.resolve("pom.xml");
        String packaging = null;
        try {
            while (Files.isRegularFile(pom) && visited.add(pom.toRealPath())) {
                Document doc = parseDocument(pom);
                Element project = doc.getDocumentElement();
                if (packaging == null) {
                    packaging = Objects.requireNonNullElse(getTagValue(project, "packaging"), "jar");
                }
                Model model = readCompilerModel(doc);
                factory.injectProfiles(model, pom, packaging);
                hierarchy.add(model);
                Element parent = getDirectChild(project, PARENT_TAG);
                if (parent == null || "".equals(getTagValue(parent, RELATIVE_PATH_TAG))) {
                    break;
                }
                String relativePath = getTagValue(parent, RELATIVE_PATH_TAG);
                Path parentPom = pom.toAbsolutePath().getParent().resolve(relativePath == null ? "../pom.xml" : relativePath);
                if (Files.isDirectory(parentPom)) {
                    parentPom = parentPom.resolve("pom.xml");
                }
                if (!Files.isRegularFile(parentPom)
                    || !matchesDeclaredParent(parent, parseDocument(parentPom).getDocumentElement())) {
                    break;
                }
                pom = parentPom;
            }
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Error reading compiler configuration from " + pom, e);
        }
        if (hierarchy.isEmpty()) {
            return null;
        }
        Model effective = hierarchy.getLast();
        for (int i = hierarchy.size() - 2; i >= 0; i--) {
            Model child = hierarchy.get(i);
            factory.inherit(child, effective);
            effective = child;
        }
        if (effective.getBuild() == null) {
            effective.setBuild(new Build());
        }
        Plugin compiler = effective.getBuild().getPluginsAsMap().get("org.apache.maven.plugins:maven-compiler-plugin");
        if (compiler == null) {
            compiler = new Plugin();
            compiler.setArtifactId("maven-compiler-plugin");
            effective.getBuild().addPlugin(compiler);
        }
        factory.injectManagement(effective);
        Xpp3Dom configuration = (Xpp3Dom) compiler.getConfiguration();
        for (var execution : compiler.getExecutions()) {
            if ("default-compile".equals(execution.getId()) && execution.getConfiguration() != null) {
                configuration = Xpp3Dom.mergeXpp3Dom(new Xpp3Dom((Xpp3Dom) execution.getConfiguration()), configuration);
            }
        }
        Map<String, String> properties = new LinkedHashMap<>();
        for (String name : effective.getProperties().stringPropertyNames()) {
            properties.put(name, effective.getProperties().getProperty(name));
        }
        for (String option : List.of("release", "source")) {
            Xpp3Dom configured = configuration == null ? null : configuration.getChild(option);
            String value = configured == null ? properties.get("maven.compiler." + option) : configured.getValue();
            value = resolveCompilerProperty(value, properties, new HashSet<>());
            if (value != null) {
                if (value.startsWith("1.")) {
                    value = value.substring(2);
                }
                if (value.matches("[1-9][0-9]*")) {
                    int version = Integer.parseInt(value);
                    return version <= 9 ? "JDK_1_" + version : "JDK_" + version;
                }
            }
        }
        return null;
    }

    @NotNull
    private static Model readCompilerModel(@NotNull Document doc) throws IOException {
        try {
            StringWriter xml = new StringWriter();
            TransformerFactory.newInstance().newTransformer().transform(new DOMSource(doc), new StreamResult(xml));
            return new MavenXpp3Reader().read(new StringReader(xml.toString()));
        } catch (TransformerException | org.codehaus.plexus.util.xml.pull.XmlPullParserException e) {
            throw new IOException("Error reading Maven compiler model", e);
        }
    }

    private static class CompilerModelFactory extends DefaultModelBuilderFactory {
        private final ModelBuildingRequest request = new DefaultModelBuildingRequest();
        private final ModelProblemCollector problems = problem -> log.warn("Maven compiler model: {}", problem.getMessage());

        void injectProfiles(@NotNull Model model, @NotNull Path pom, @NotNull String packaging) {
            Properties systemProperties = new Properties();
            System.getenv().forEach((name, value) -> systemProperties.setProperty(
                "env." + (File.separatorChar == '\\' ? name.toUpperCase(Locale.ENGLISH) : name), value
            ));
            systemProperties.putAll(System.getProperties());
            var context = new DefaultProfileActivationContext()
                .setProjectDirectory(pom.toAbsolutePath().getParent().toFile())
                .setProjectProperties(model.getProperties())
                .setUserProperties(Map.of("packaging", packaging))
                .setSystemProperties(systemProperties);
            for (var profile : newProfileSelector().getActiveProfiles(model.getProfiles(), context, problems)) {
                newProfileInjector().injectProfile(model, profile, request, problems);
            }
        }

        void inherit(@NotNull Model child, @NotNull Model parent) {
            newInheritanceAssembler().assembleModelInheritance(child, parent, request, problems);
        }

        void injectManagement(@NotNull Model model) {
            newPluginManagementInjector().injectManagement(model, request, problems);
        }
    }

    private static boolean matchesDeclaredParent(@NotNull Element declared, @NotNull Element candidate) {
        Element candidateParent = getDirectChild(candidate, PARENT_TAG);
        for (String coordinate : List.of("groupId", "artifactId", "version")) {
            String value = getTagValue(candidate, coordinate);
            if (value == null && candidateParent != null && !"artifactId".equals(coordinate)) {
                value = getTagValue(candidateParent, coordinate);
            }
            String expected = getTagValue(declared, coordinate);
            if (!Objects.equals(expected, value)
                && !("version".equals(coordinate) && matchesParentVersionRange(expected, value))) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesParentVersionRange(@Nullable String expected, @Nullable String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        try {
            var versions = new GenericVersionScheme();
            VersionConstraint constraint = versions.parseVersionConstraint(expected);
            return constraint.getRange() != null && constraint.containsVersion(versions.parseVersion(actual));
        } catch (InvalidVersionSpecificationException e) {
            return false;
        }
    }

    @Nullable
    private static String resolveCompilerProperty(
        @Nullable String value,
        @NotNull Map<String, String> properties,
        @NotNull Set<String> visited
    ) {
        if (value == null) {
            return null;
        }
        Matcher matcher = Pattern.compile("\\$\\{([^}]+)}").matcher(value);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String property = matcher.group(1);
            if (!visited.add(property)) {
                return null;
            }
            String replacement = resolveCompilerProperty(properties.get(property), properties, visited);
            visited.remove(property);
            if (replacement == null) {
                return null;
            }
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
        }
        return matcher.appendTail(resolved).toString();
    }

    @NotNull
    private static List<MavenDependency> parseDependencies(@NotNull Path path) {
        Path pomXMl = path.resolve("pom.xml");
        try {
            // Parse the pom.xml file.
            Document doc = parseDocument(pomXMl);
            List<MavenDependency> managedDependencies = listManagedDependencies(doc, path.toFile());
            List<Element> dependencies = listProjectDependencies(doc, pomXMl);
            List<MavenDependency> dependencyList = new ArrayList<>();
            for (Element dependencyElement : dependencies) {
                String groupId = getTagValue(dependencyElement, "groupId");
                String artifactId = getTagValue(dependencyElement, "artifactId");
                String unresolvedVersion = getTagValue(dependencyElement, "version");
                if (groupId == null || groupId.isEmpty() ||
                    artifactId == null || artifactId.isEmpty()) {
                    log.warn("Skipping dependency with missing groupId or artifactId: {}:{}", groupId, artifactId);
                    continue;
                }
                String version = resolveVersion(doc, groupId, artifactId, unresolvedVersion, new LinkedHashSet<>(), path.toFile());
                if (version != null && !version.startsWith("${")) {
                    List<MavenDependency> exclusions = listExclusions(dependencyElement);
                    String scope = getTagValue(dependencyElement, "scope");
                    String type = getTagValue(dependencyElement, "type");
                    if ("pom".equals(type) && "import".equals(scope)) {
                        continue;
                    }
                    dependencyList.add(new MavenDependency(groupId, artifactId, version, exclusions, scope));
                }
            }
            // if version not found check parent
            tryToDownloadNonProvidedDependencies(dependencyList, managedDependencies);
            return dependencyList;
        } catch (Exception e) {
            log.error("Error processing pom.xml", e);
            return List.of();
        }
    }

    @NotNull
    private static List<Element> listProjectDependencies(@NotNull Document doc, @NotNull Path pomPath)
        throws IOException, ParserConfigurationException, SAXException {
        Map<String, Element> dependencies = new LinkedHashMap<>();
        Set<Path> visited = new HashSet<>();
        while (visited.add(pomPath.toRealPath())) {
            for (Element dependency : listProjectDependencies(doc)) {
                String type = getTagValue(dependency, "type");
                String classifier = getTagValue(dependency, "classifier");
                String key = getTagValue(dependency, "groupId") + ":" + getTagValue(dependency, "artifactId")
                    + ":" + (type == null ? "jar" : type) + ":" + (classifier == null ? "" : classifier);
                dependencies.putIfAbsent(key, dependency);
            }
            File parentPom = getParentPomFile(doc, pomPath.toFile());
            if (parentPom == null || !parentPom.isFile()) {
                break;
            }
            pomPath = parentPom.toPath();
            doc = parseDocument(pomPath);
        }
        return new ArrayList<>(dependencies.values());
    }

    @NotNull
    private static List<Element> listProjectDependencies(@NotNull Document doc) {
        Element project = doc.getDocumentElement();
        Element dependenciesElement = getDirectChild(project, "dependencies");
        if (dependenciesElement == null) {
            return List.of();
        }
        return getDirectChildren(dependenciesElement, "dependency");
    }

    @NotNull
    private static List<MavenDependency> listManagedDependencies(
        @NotNull Document doc,
        @NotNull File currentPomFile
    ) throws IOException, ParserConfigurationException, SAXException {
        Map<String, MavenDependency> managedDependencies = new LinkedHashMap<>();
        collectManagedDependencies(
            doc,
            currentPomFile,
            new LinkedHashSet<>(),
            new LinkedHashSet<>(),
            managedDependencies
        );
        return new ArrayList<>(managedDependencies.values());
    }

    private static void collectManagedDependencies(
        @NotNull Document doc,
        @NotNull File currentPomFile,
        @NotNull LinkedHashSet<String> visitedPomPaths,
        @NotNull LinkedHashSet<String> visitedBomCoordinates,
        @NotNull Map<String, MavenDependency> managedDependencies
    ) throws IOException, ParserConfigurationException, SAXException {
        List<MavenDependency> importedBomDependencies = new ArrayList<>();
        for (Element dependency : listDependencyManagementDependencies(doc)) {
            String groupId = getTagValue(dependency, "groupId");
            String artifactId = getTagValue(dependency, "artifactId");
            String unresolvedVersion = getTagValue(dependency, "version");
            if (groupId == null || artifactId == null || unresolvedVersion == null) {
                continue;
            }

            String version = resolveVersion(
                doc,
                groupId,
                artifactId,
                unresolvedVersion,
                visitedPomPaths,
                currentPomFile
            );
            if (version == null || version.startsWith("${")) {
                continue;
            }

            String type = getTagValue(dependency, "type");
            String scope = getTagValue(dependency, "scope");
            if ("pom".equals(type) && "import".equals(scope)) {
                importedBomDependencies.add(new MavenDependency(groupId, artifactId, version, List.of()));
                continue;
            }

            managedDependencies.put(
                toManagementKey(groupId, artifactId),
                new MavenDependency(groupId, artifactId, version, List.of())
            );
        }

        for (MavenDependency importedBomDependency : importedBomDependencies) {
            if (!visitedBomCoordinates.add(importedBomDependency.getCoordinates())) {
                continue;
            }

            Path downloadedDependencyPath = resolveBomDependency(importedBomDependency);
            if (downloadedDependencyPath == null) {
                continue;
            }

            Document bomDoc = parseDocument(downloadedDependencyPath);
            Map<String, MavenDependency> bomManagedDependencies = new LinkedHashMap<>();
            collectManagedDependencies(
                bomDoc,
                downloadedDependencyPath.toFile(),
                new LinkedHashSet<>(),
                visitedBomCoordinates,
                bomManagedDependencies
            );
            mergeManagedDependencies(managedDependencies, bomManagedDependencies);
        }

        File parentPom = getParentPomFile(doc, currentPomFile);
        if (parentPom == null || !parentPom.exists() || !visitedPomPaths.add(parentPom.getAbsolutePath())) {
            return;
        }

        try {
            Document parentDoc = parseDocument(parentPom.toPath());
            Map<String, MavenDependency> parentManagedDependencies = new LinkedHashMap<>();
            collectManagedDependencies(
                parentDoc,
                parentPom,
                visitedPomPaths,
                visitedBomCoordinates,
                parentManagedDependencies
            );
            mergeManagedDependencies(managedDependencies, parentManagedDependencies);
        } catch (Exception e) {
            log.info("Failed to parse parent pom.xml: {}", parentPom, e);
        }
    }

    private static void mergeManagedDependencies(
        @NotNull Map<String, MavenDependency> target,
        @NotNull Map<String, MavenDependency> source
    ) {
        for (Map.Entry<String, MavenDependency> sourceEntry : source.entrySet()) {
            target.putIfAbsent(sourceEntry.getKey(), sourceEntry.getValue());
        }
    }

    @NotNull
    private static String toManagementKey(@NotNull String groupId, @NotNull String artifactId) {
        return groupId + ":" + artifactId;
    }

    @Nullable
    private static File getParentPomFile(@NotNull Document doc, @NotNull File currentPomFile) {
        NodeList parentNodes = doc.getElementsByTagName(PARENT_TAG);
        if (parentNodes.getLength() == 0) {
            return null;
        }

        Element parent = (Element) parentNodes.item(0);
        String relativePath = getTagValue(parent, RELATIVE_PATH_TAG);
        if (relativePath == null || relativePath.isBlank()) {
            relativePath = "../pom.xml";
        }
        if (!relativePath.endsWith("pom.xml")) {
            relativePath = relativePath + "/pom.xml";
        }

        return new File(
            currentPomFile.isDirectory() ? currentPomFile : currentPomFile.getParentFile(),
            relativePath
        ).getAbsoluteFile();
    }

    @NotNull
    private static List<MavenDependency> listExclusions(@NotNull Element dependencyElement) {
        NodeList exclusionsNodes = dependencyElement.getElementsByTagName("exclusions");
        if (exclusionsNodes.getLength() == 0) {
            return List.of();
        }
        Element exclusionsElement = (Element) exclusionsNodes.item(0);
        NodeList exclusionNodes = exclusionsElement.getElementsByTagName("exclusion");
        List<MavenDependency> exclusions = new ArrayList<>();
        for (int i = 0; i < exclusionNodes.getLength(); i++) {
            Element exclusionElement = (Element) exclusionNodes.item(i);
            String groupId = getTagValue(exclusionElement, "groupId");
            String artifactId = getTagValue(exclusionElement, "artifactId");
            exclusions.add(new MavenDependency(groupId, artifactId, null, List.of()));
        }
        return exclusions;
    }

    @Nullable
    // Helper method to retrieve the text content of a given tag from an Element.
    private static String getTagValue(@NotNull Element element, @NotNull String tag) {
        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && tag.equals(node.getNodeName())) {
                return node.getTextContent().trim();
            }
        }
        return null;
    }

    @Nullable
    // Helper method to retrieve the text content of the first occurrence of a given tag from the Document.
    private static String getTagValue(@NotNull Document doc, @NotNull String tag) {
        Element root = doc.getDocumentElement();
        NodeList children = root.getChildNodes();

        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && tag.equals(node.getNodeName())) {
                return node.getTextContent().trim();
            }
        }
        return null;
    }

    @Nullable
    private static String resolveVersion(
        @NotNull Document doc,
        @NotNull String groupID,
        @NotNull String artifactID,
        @Nullable String version,
        @NotNull LinkedHashSet<String> visitedPomPaths,
        @NotNull File currentPomFile
    ) throws IOException, ParserConfigurationException, SAXException {
        if (version == null) {
            // Try to get version from <parent>
            return resolveDependencyManagementVersionRecursive(doc, groupID, artifactID, currentPomFile, visitedPomPaths);
        }

        if (version.startsWith("${") && version.endsWith("}")) {
            String propertyName = version.substring(2, version.length() - 1);
            return resolveProperty(doc, propertyName, visitedPomPaths, currentPomFile);
        }

        return version;
    }


    private static String getProjectVersion(
        @NotNull Document doc,
        @NotNull File currentPomFile,
        @NotNull LinkedHashSet<String> visitedPomPaths
    ) {
        String version = getTagValue(doc.getDocumentElement(), "version");
        if (version != null) {
            return version;
        }

        // Fall back to parent's version
        return getParentTagValue(doc, "version", currentPomFile, visitedPomPaths);
    }

    private static String resolveProperty(
        @NotNull Document doc,
        @NotNull String propertyName,
        @NotNull LinkedHashSet<String> visitedPomPaths,
        @NotNull File currentPomFile
    ) {
        // Handle built-in Maven properties
        switch (propertyName) {
            case "project.version":
            case "version":
                return getProjectVersion(doc, currentPomFile, visitedPomPaths);
            case "project.parent.version":
                return getParentTagValue(doc, "version", currentPomFile, visitedPomPaths);
            default:
                // Continue to search for the property in the pom.xml
                break;
        }
        String foundPropertyValue = searchForLatestProperty(propertyName, visitedPomPaths);
        if (foundPropertyValue != null) {
            return foundPropertyValue;
        }
        // Check if the property was previously
        // Try from <properties>
        NodeList propsNodes = doc.getElementsByTagName("properties");
        if (propsNodes.getLength() > 0) {
            Element properties = (Element) propsNodes.item(0);
            String value = getTagValue(properties, propertyName);
            if (value != null && !value.startsWith("${")) {
                return value;
            } else if (value != null) {
                return resolveProperty(doc, value, visitedPomPaths, currentPomFile);
            }
        }

        // Try from <parent>/<properties>
        return getParentTagValue(doc, propertyName, currentPomFile, visitedPomPaths);
    }

    private static String searchForLatestProperty(@NotNull String propertyName, @NotNull LinkedHashSet<String> visitedPomPaths) {
        for (String visitedPomPath : visitedPomPaths) {
            File visitedPomFile = new File(visitedPomPath);
            if (!visitedPomFile.exists()) {
                continue; // Skip non-existing POMs
            }
            try {
                Document parentDoc = parseDocument(visitedPomFile.toPath());
                NodeList propsNodes = parentDoc.getElementsByTagName("properties");
                if (propsNodes.getLength() > 0) {
                    Element properties = (Element) propsNodes.item(0);
                    String propertyValue = getTagValue(properties, propertyName);
                    if (propertyValue != null && !propertyValue.startsWith("${")) {
                        return propertyValue;
                    }
                }
            } catch (Exception e) {
                log.info("Failed to parse parent pom.xml: {}", visitedPomFile, e);
            }
        }
        return null;
    }

    private static String getDependencyManagementVersion(
        @NotNull Document doc,
        @NotNull String groupId,
        @NotNull String artifactId,
        @NotNull LinkedHashSet<String> visitedPomPaths,
        @NotNull File currentPomFile
    ) throws IOException, ParserConfigurationException, SAXException {
        for (Element dependency : listDependencyManagementDependencies(doc)) {
            String gid = getTagValue(dependency, "groupId");
            String aid = getTagValue(dependency, "artifactId");

            if (groupId.equals(gid) && artifactId.equals(aid)) {
                return resolveVersion(doc, groupId, artifactId, getTagValue(dependency, "version"), visitedPomPaths, currentPomFile);
            }
        }
        return null;
    }

    @Nullable
    private static String resolveDependencyManagementVersionRecursive(
        @NotNull Document doc,
        @NotNull String groupId,
        @NotNull String artifactId,
        @NotNull File currentPomFile,
        @NotNull LinkedHashSet<String> visitedPomPaths
    ) throws IOException, ParserConfigurationException, SAXException {

        // Check local dependencyManagement
        String version = getDependencyManagementVersion(doc, groupId, artifactId, visitedPomPaths, currentPomFile);
        if (version != null) {
            return version;
        }
        String versionFromBoms = tryToGetVersionFromBoms(doc, groupId, artifactId, currentPomFile, visitedPomPaths);
        if (versionFromBoms != null) {
            return versionFromBoms;
        }

        // Check parent if not found
        NodeList parentNodes = doc.getElementsByTagName(PARENT_TAG);
        if (parentNodes.getLength() > 0) {
            Element parent = (Element) parentNodes.item(0);
            String relativePath = getTagValue(parent, RELATIVE_PATH_TAG);
            if (relativePath == null || relativePath.isBlank()) {
                relativePath = "../pom.xml"; // default
            }
            if (!relativePath.endsWith("pom.xml")) {
                relativePath = relativePath + "/pom.xml";
            }

            File parentPom = new File(
                currentPomFile.isDirectory() ? currentPomFile : currentPomFile.getParentFile(),
                relativePath
            ).getAbsoluteFile();

            if (!parentPom.exists() || visitedPomPaths.contains(parentPom.getAbsolutePath())) {
                return null;
            }

            visitedPomPaths.add(parentPom.getAbsolutePath());

            try {
                Document parentDoc = parseDocument(parentPom.toPath());

                return resolveDependencyManagementVersionRecursive(parentDoc, groupId, artifactId, parentPom, visitedPomPaths);

            } catch (Exception e) {
                log.info("Failed to parse parent pom.xml: {}", parentPom, e);
            }
        }

        return null;
    }

    private static String tryToGetVersionFromBoms(
        @NotNull Document doc,
        @NotNull String groupId,
        @NotNull String artifactId,
        @NotNull File currentPomFile,
        @NotNull LinkedHashSet<String> visitedPomPaths
    ) throws IOException, ParserConfigurationException, SAXException {
        return tryToGetVersionFromBoms(doc, groupId, artifactId, currentPomFile, visitedPomPaths, new LinkedHashSet<>());
    }

    private static String tryToGetVersionFromBoms(
        @NotNull Document doc,
        @NotNull String groupId,
        @NotNull String artifactId,
        @NotNull File currentPomFile,
        @NotNull LinkedHashSet<String> visitedPomPaths,
        @NotNull LinkedHashSet<String> visitedBomCoordinates
    ) throws IOException, ParserConfigurationException, SAXException {
        List<MavenDependency> mavenDependencies = listBOMDependencies(doc, visitedPomPaths, currentPomFile);
        for (MavenDependency bomDependency : mavenDependencies) {
            if (!visitedBomCoordinates.add(bomDependency.getCoordinates())) {
                continue;
            }

            Path downloadedDependencyPath = resolveBomDependency(bomDependency);
            if (downloadedDependencyPath == null) {
                continue;
            }

            Document bomDoc = parseDocument(downloadedDependencyPath);
            String dependencyManagementVersion = getDependencyManagementVersion(
                bomDoc,
                groupId,
                artifactId,
                new LinkedHashSet<>(),
                downloadedDependencyPath.toFile()
            );
            if (dependencyManagementVersion != null) {
                return dependencyManagementVersion;
            }

            String versionFromImportedBoms = tryToGetVersionFromBoms(
                bomDoc,
                groupId,
                artifactId,
                downloadedDependencyPath.toFile(),
                visitedPomPaths,
                visitedBomCoordinates
            );
            if (versionFromImportedBoms != null) {
                return versionFromImportedBoms;
            }
        }
        return null;
    }

    @Nullable
    private static Path resolveBomDependency(@NotNull MavenDependency bomDependency) {
        if (!MavenLocalArtifactRegistry.INSTANCE.isLocalThirdParty(bomDependency)) {
            try {
                Pair<MavenDependency, Path> resolvedDependency = MavenArtifactDownloader.resolvePom(bomDependency);
                MavenLocalArtifactRegistry.INSTANCE.addLocalThirdPartyDependency(
                    resolvedDependency.getFirst(),
                    resolvedDependency.getSecond()
                );
            } catch (ArtifactResolutionException e) {
                log.error("Failed to resolve BOM dependency: {}", bomDependency, e);
            }
        }
        Path downloadedDependencyPath = MavenLocalArtifactRegistry.INSTANCE.getDowloadedDependencyPath(bomDependency);
        if (downloadedDependencyPath == null) {
            log.warn("Could not locate resolved BOM dependency: {}", bomDependency);
        }
        return downloadedDependencyPath;
    }

    @NotNull
    private static Document parseDocument(@NotNull Path pomPath) throws IOException, ParserConfigurationException, SAXException {
        if (generationActive) {
            try {
                Document cached = pomDocuments.computeIfAbsent(pomPath.toAbsolutePath().normalize(), path -> {
                    try {
                        return openDocument(path);
                    } catch (IOException | ParserConfigurationException | SAXException e) {
                        throw new PomReadException(e);
                    }
                });
                synchronized (cached) {
                    return (Document) cached.cloneNode(true);
                }
            } catch (PomReadException e) {
                throw new IOException("Error reading " + pomPath, e.getCause());
            }
        }
        return openDocument(pomPath);
    }

    private static Document openDocument(@NotNull Path pomPath) throws IOException, ParserConfigurationException, SAXException {
        try (var inputStream = Files.newInputStream(pomPath)) {
            if (generationActive) {
                pomOpens.computeIfAbsent(pomPath, ignored -> new LongAdder()).increment();
            }
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(inputStream);
            doc.getDocumentElement().normalize();
            return doc;
        }
    }

    private static class PomReadException extends RuntimeException {
        private PomReadException(Exception cause) {
            super(cause);
        }
    }

    private static List<MavenDependency> listBOMDependencies(
        Document doc,
        LinkedHashSet<String> visitedPomPaths,
        File currentPomFile
    ) throws IOException, ParserConfigurationException, SAXException {
        List<MavenDependency> bomDependencies = new ArrayList<>();
        // Check BOM (dependencyManagement with type "pom")
        for (Element dependency : listDependencyManagementDependencies(doc)) {
            if (!"pom".equals(getTagValue(dependency, "type")) || !"import".equals(getTagValue(dependency, "scope"))) {
                continue; // Only consider BOMs
            }
            // TODO potentially resolve local BOMS
            String gid = getTagValue(dependency, "groupId");
            String aid = getTagValue(dependency, "artifactId");
            String bomVersion = getTagValue(dependency, "version");
            if (gid == null || aid == null || bomVersion == null) {
                log.warn("Skipping BOM dependency with missing groupId, artifactId or version: {}:{}:{}", gid, aid, bomVersion);
                continue;
            }
            bomVersion = resolveVersion(doc, gid, aid, bomVersion, visitedPomPaths, currentPomFile);
            bomDependencies.add(new MavenDependency(gid, aid, bomVersion, List.of()));
        }
        return bomDependencies;
    }

    @NotNull
    private static List<Element> listDependencyManagementDependencies(@NotNull Document doc) {
        Element project = doc.getDocumentElement();
        Element dependencyManagement = getDirectChild(project, "dependencyManagement");
        if (dependencyManagement == null) {
            return List.of();
        }
        Element dependencies = getDirectChild(dependencyManagement, "dependencies");
        if (dependencies == null) {
            return List.of();
        }
        return getDirectChildren(dependencies, "dependency");
    }

    @Nullable
    private static Element getDirectChild(@NotNull Element parent, @NotNull String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && tagName.equals(node.getNodeName())) {
                return (Element) node;
            }
        }
        return null;
    }

    @NotNull
    private static List<Element> getDirectChildren(@NotNull Element parent, @NotNull String tagName) {
        List<Element> childrenByTag = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && tagName.equals(node.getNodeName())) {
                childrenByTag.add((Element) node);
            }
        }
        return childrenByTag;
    }

    public static String getParentTagValue(Document doc, String tag, File currentPomFile, LinkedHashSet<String> visitedPomPaths) {
        NodeList parentNodes = doc.getElementsByTagName(PARENT_TAG);
        if (parentNodes.getLength() > 0) {
            Element parent = (Element) parentNodes.item(0);
            String relativePath = getTagValue(parent, RELATIVE_PATH_TAG);
            if (relativePath == null || relativePath.isBlank()) {
                relativePath = "../pom.xml"; // default
            }
            if (!relativePath.endsWith("pom.xml")) {
                relativePath = relativePath + "/pom.xml"; // remove "pom.xml"
            }
            File parentPom = new File(
                currentPomFile.isDirectory() ? currentPomFile : currentPomFile.getParentFile(),
                relativePath
            ).getAbsoluteFile();

            // Prevent infinite loop
            if (visitedPomPaths.contains(parentPom.getAbsolutePath()) || !parentPom.exists()) {
                return null;
            }

            visitedPomPaths.add(parentPom.getAbsolutePath());

            try {
                Document parentDoc = parseDocument(parentPom.toPath());

                // Try to resolve tag in parent
                if ("version".equals(tag)) {
                    return getTagValue(parent, tag); // version is directly in <parent>
                } else {
                    return resolveProperty(parentDoc, tag, visitedPomPaths, parentPom);
                }
            } catch (Exception e) {
                log.info("Failed to parse parent pom.xml: {}", parentPom, e);
            }
        }

        return null;
    }

    private static void tryToDownloadNonProvidedDependencies(
        @NotNull List<MavenDependency> dependencyList,
        @NotNull List<MavenDependency> managedDependencies
    ) throws DependencyResolutionException, NoLocalRepositoryManagerException {
        List<MavenDependency> dependenciesToDownload = dependencyList.stream()
            .filter(it -> !MavenLocalArtifactRegistry.INSTANCE.isProvided(it))
            .toList();
        List<Pair<MavenDependency, Path>> resolvedDependencies = MavenArtifactDownloader.resolve(
            dependenciesToDownload,
            managedDependencies,
            false
        );
        for (Pair<MavenDependency, Path> resolvedDependency : resolvedDependencies) {
            MavenLocalArtifactRegistry.INSTANCE.addLocalThirdPartyDependency(
                resolvedDependency.getFirst(),
                resolvedDependency.getSecond()
            );
            if (!MavenLocalArtifactRegistry.INSTANCE.isProvided(resolvedDependency.getFirst())) {
                dependencyList.add(resolvedDependency.getFirst());
            }
        }
    }
}
