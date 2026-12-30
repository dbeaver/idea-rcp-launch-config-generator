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
package org.jkiss.tools.rcplaunchconfig.producers.iml;

import com.dbeaver.osgi.dependency.processing.BundleInfo;
import com.dbeaver.osgi.dependency.processing.PathsManager;
import com.dbeaver.osgi.dependency.processing.Result;
import com.dbeaver.osgi.dependency.processing.resolvers.ManifestParser;
import com.dbeaver.osgi.dependency.processing.util.Version;
import com.dbeaver.osgi.dependency.processing.util.VersionRange;
import org.jkiss.code.NotNull;
import org.jkiss.tools.rcplaunchconfig.maven.model.MavenDependency;
import org.jkiss.tools.rcplaunchconfig.maven.processors.MavenPomProcessor;
import org.jkiss.tools.rcplaunchconfig.maven.registry.MavenLocalArtifactRegistry;
import org.jkiss.utils.Pair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ForkJoinPool;
import java.util.jar.Manifest;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;

import static org.junit.jupiter.api.Assertions.*;

class IMLConfigurationProducerTest {
    @TempDir
    Path tempDir;

    @Test
    void setsNativeAppearanceOnlyForMacLaunches() throws Exception {
        initPaths(createModule("services", "com.dbeaver.test.launch", false));
        Result product = new Result();
        product.setProductInfo("Test", "test.uid", "test.product", "test.app", "1.0.0");
        IMLConfigurationProducer producer = new IMLConfigurationProducer();
        producer.generateIMLFiles(product, tempDir.resolve("repository/test.product"));
        producer.generateImplConfiguration();

        Document config = readXml(PathsManager.INSTANCE.getImlModulesPath().resolve(".idea/runConfigurations/RUN_Test.xml"));
        String program = evaluate(config, "string(//option[@name='PROGRAM_PARAMETERS']/@value)");
        String vm = evaluate(config, "string(//option[@name='VM_PARAMETERS']/@value)");
        String option = "-NSRequiresAquaSystemAppearance";
        assertFalse(vm.contains(option));
        if (OS.MAC.isCurrentOs()) {
            String[] parts = program.split(" -vmargs ", 2);
            assertEquals(2, parts.length);
            assertFalse(parts[0].contains(option));
            assertTrue(parts[1].contains(option + " YES"));
        } else {
            assertFalse(program.contains(option));
        }
    }

    @Test
    void resolvesMissingBundleClasspathJarFromMavenDependencies() throws Exception {
        Path jar = tempDir.resolve("spring-core-6.0.jar");
        Files.write(jar, new byte[]{1});
        MavenDependency dependency = new MavenDependency("org.springframework", "spring-core", "6.0", List.of());
        MavenLocalArtifactRegistry.INSTANCE.addLocalThirdPartyDependency(dependency, jar);

        assertEquals(jar, IMLConfigurationProducer.findMavenClasspathJar("lib/spring-core.jar", List.of(dependency)));
        assertNull(IMLConfigurationProducer.findMavenClasspathJar("lib/other.jar", List.of(dependency)));
    }

    @Test
    void generatesMavenLanguageLevelFromInheritedCompilerProperties() throws Exception {
        Path service = createModule("services", "com.dbeaver.test.language", false);
        Path parentPom = service.getParent().resolve("pom.xml");
        Files.writeString(parentPom, """
            <project><groupId>com.dbeaver.test</groupId><artifactId>test-parent</artifactId><version>1.0.0</version><properties>
                <java.version>25</java.version>
                <maven.compiler.source>${java.version}</maven.compiler.source>
            </properties></project>
            """);
        initPaths(service);

        new IMLConfigurationProducer().generateImplConfiguration();
        assertEquals("JDK_25", evaluate(readIml(service), "string(//component/@LANGUAGE_LEVEL)"));

        Files.writeString(parentPom, "<project/>");
        new IMLConfigurationProducer().generateImplConfiguration();
        assertEquals("0", evaluate(readIml(service), "count(//component/@LANGUAGE_LEVEL)"));
    }

    @Test
    void discoversNestedAndStandaloneMavenModulesOnlyUnderSelectedRoots() throws Exception {
        final Path service = createModule("server/services", "example.service", false, "example.model");
        final Path model = createModule("server", "example.model", false);
        final Path tool = createModule("tools", "example.tool", false);
        final Path explicit = createModule("other", "example.explicit", false);
        final Path outside = createModule("other", "example.unselected", false);
        final Path generated = createModule("server/target", "example.generated", false);
        final Path fixture = createModule("server/services/example.service/src/test/resources", "example.fixture", false);
        Files.writeString(model.getParent().resolve("pom.xml"), """
            <project><packaging>pom</packaging><modules>
                <module>services/example.service</module><module>example.model</module>
            </modules></project>
            """);
        Properties settings = new Properties();
        settings.setProperty("mavenModuleRoots", "repository/server; repository/tools;repository/server/services;missing");
        settings.setProperty("additionalModuleRoots", "repository/tools/example.tool");
        initPaths(explicit, settings);

        new IMLConfigurationProducer().generateImplConfiguration();

        assertModuleListedOnce(explicit);
        assertModuleListedOnce(service);
        assertModuleListedOnce(model);
        assertModuleListedOnce(tool);
        assertModuleDependency(service, model);
        assertEquals("1", evaluate(readIml(tool), "count(//sourceFolder)"));
        for (Path excluded : List.of(model.getParent(), outside, generated, fixture)) {
            assertFalse(Files.exists(imlPath(excluded)), excluded.toString());
        }
    }

    @Test
    void generatesMavenOnlyBundleDependenciesRecursively() throws Exception {
        final Path api = createModule("bundles", "com.dbeaver.test.api", true, "com.dbeaver.test.model");
        Path model = createModule("bundles", "com.dbeaver.test.model", true, "com.dbeaver.test.api");
        createModule("bundles", "com.dbeaver.test.unused", true);
        Path service = createModule("services", "com.dbeaver.test.service", false, "com.dbeaver.test.api");
        initPaths(service);

        IMLConfigurationProducer producer = new IMLConfigurationProducer();
        Result result = new Result();
        producer.generateIMLFiles(result, null);
        assertEquals(api, MavenLocalArtifactRegistry.INSTANCE.getProvidedDependencyPath(
            new MavenDependency("com.dbeaver.test", "com.dbeaver.test.api", "1.0.0", List.of())
        ));
        producer.generateImplConfiguration();

        assertModuleDependency(service, api);
        assertModuleDependency(api, model);
        assertModuleDependency(model, api);
        for (Path module : List.of(service, api, model)) {
            assertModuleListedOnce(module);
            Document iml = readIml(module);
            assertEquals("1", evaluate(iml, "count(//sourceFolder[contains(@url, '/src/main/java')])"));
            assertEquals("1", evaluate(iml, "count(//output[contains(@url, '/target/classes')])"));
            assertEquals("false", evaluate(iml, "string(//component[@name='NewModuleRootManager']/@inherit-compiler-output)"));
        }
        assertFalse(Files.exists(PathsManager.INSTANCE.getImlModulesPath().resolve("com.dbeaver.test.unused.iml")));
        assertTrue(result.getBundlesByNames().isEmpty());
    }

    @Test
    void preservesBundleModuleAlreadyGeneratedForAnotherProduct() throws Exception {
        Path api = createModule("bundles", "com.dbeaver.test.shared", true);
        Path service = createModule("services", "com.dbeaver.test.consumer", false, "com.dbeaver.test.shared");
        initPaths(service);

        IMLConfigurationProducer producer = new IMLConfigurationProducer();
        producer.generateIMLFiles(new Result(), null);
        Result otherProduct = new Result();
        try (var input = Files.newInputStream(api.resolve("META-INF/MANIFEST.MF"))) {
            otherProduct.addBundle(ManifestParser.parseManifest(api, null, new Manifest(input)));
        }
        producer.generateIMLFiles(otherProduct, null);
        String bundleConfig = Files.readString(imlPath(api));
        producer.generateImplConfiguration();

        assertModuleDependency(service, api);
        assertModuleListedOnce(api);
        assertEquals(bundleConfig, Files.readString(imlPath(api)));
        assertEquals("JDK_21", evaluate(readIml(api), "string(//component/@LANGUAGE_LEVEL)"));
        assertEquals("false", evaluate(readIml(api), "string(//component/@inherit-compiler-output)"));
        assertEquals("1", evaluate(readIml(api), "count(//output[contains(@url, '/target/classes')])"));
        assertEquals("1", evaluate(readIml(api), "count(//output-test[contains(@url, '/target/test-classes')])"));
    }

    @Test
    void listsSharedAndProductSpecificModulesOnceAfterParallelGeneration() throws Exception {
        Path service = createModule("services", "com.dbeaver.test.parallel", false);
        initPaths(service);
        Path features = tempDir.resolve("repository/features");
        Path shared = features.resolve("com.dbeaver.test.feature.shared");
        List<Path> uniqueFeatures = new ArrayList<>();
        List<Result> products = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Path unique = features.resolve("com.dbeaver.test.feature." + i);
            uniqueFeatures.add(unique);
            Result result = new Result();
            result.addResolvedFeature(shared.getFileName().toString(), shared.resolve("feature.xml").toFile());
            result.addResolvedFeature(unique.getFileName().toString(), unique.resolve("feature.xml").toFile());
            products.add(result);
        }

        IMLConfigurationProducer producer = new IMLConfigurationProducer();
        try (ForkJoinPool pool = new ForkJoinPool(4)) {
            pool.submit(() -> products.parallelStream().forEach(product -> {
                try {
                    producer.generateIMLFiles(product, null);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            })).join();
        }
        producer.generateImplConfiguration();

        assertModuleListedOnce(shared);
        for (Path unique : uniqueFeatures) {
            assertModuleListedOnce(unique);
        }
    }

    @Test
    void externalSourceFolderDoesNotStealSourcesFromOwningModule() throws Exception {
        Path canonical = createModule("bundles", "com.dbeaver.test.mongodb", true);
        Path legacy = createModule("bundles", "com.dbeaver.test.mongodb.legacy", true);
        Files.writeString(legacy.resolve("build.properties"),
            "source.. = ../com.dbeaver.test.mongodb/src/main/java/\noutput.. = target/classes/\n");
        initPaths(canonical);

        Result result = new Result();
        for (Path bundle : List.of(canonical, legacy)) {
            try (var input = Files.newInputStream(bundle.resolve("META-INF/MANIFEST.MF"))) {
                result.addBundle(ManifestParser.parseManifest(bundle, null, new Manifest(input)));
            }
        }
        new IMLConfigurationProducer().generateIMLFiles(result, null);

        assertEquals("1", evaluate(readIml(canonical), "count(//sourceFolder[contains(@url, 'com.dbeaver.test.mongodb/src/main/java')])"));
        assertEquals("0", evaluate(readIml(legacy), "count(//sourceFolder[contains(@url, 'com.dbeaver.test.mongodb/src/main/java')])"));
    }

    @Test
    void includesCompileDependenciesForExplicitlyConfiguredOsgiModule() throws Exception {
        Path nativeApi = createModule("services", "com.dbeaver.test.native.api", false);
        Path wrapper = createModule("bundles", "com.dbeaver.test.wrapper", true, "com.dbeaver.test.native.api");
        Path ordinary = createModule("bundles", "com.dbeaver.test.ordinary", true, "com.dbeaver.test.native.api");
        initPaths(wrapper);
        MavenLocalArtifactRegistry.INSTANCE.addProvidedDependency(
            new MavenDependency("com.dbeaver.test", "com.dbeaver.test.native.api", "1.0.0", List.of()), nativeApi);

        Result result = new Result();
        for (Path bundle : List.of(wrapper, ordinary)) {
            try (var input = Files.newInputStream(bundle.resolve("META-INF/MANIFEST.MF"))) {
                result.addBundle(ManifestParser.parseManifest(bundle, null, new Manifest(input)));
            }
        }
        IMLConfigurationProducer producer = new IMLConfigurationProducer();
        producer.generateIMLFiles(result, null);
        producer.generateImplConfiguration();

        assertModuleDependency(wrapper, nativeApi);
        assertModuleListedOnce(wrapper);
        assertModuleListedOnce(nativeApi);
        assertEquals("0", evaluate(readIml(ordinary),
            "count(//orderEntry[@module-name='com.dbeaver.test.native.api'])"));
        assertEquals("JDK_21", evaluate(readIml(wrapper), "string(//component/@LANGUAGE_LEVEL)"));
    }

    @Test
    void fragmentInheritsHostRequirementsAndPackageImports() throws Exception {
        Path host = createModule("bundles", "com.dbeaver.test.host", true);
        Path required = createModule("bundles", "com.dbeaver.test.required", true);
        Path imported = createModule("bundles", "com.dbeaver.test.imported", true);
        Path shared = createModule("bundles", "com.dbeaver.test.shared.dependency", true);
        Path transitive = createModule("bundles", "com.dbeaver.test.transitive", true);
        Path fragment = createModule("tests", "com.dbeaver.test.fragment", true);
        Path consumer = createModule("bundles", "com.dbeaver.test.host.consumer", true);
        Files.writeString(host.resolve("META-INF/MANIFEST.MF"), """
            Manifest-Version: 1.0
            Bundle-SymbolicName: com.dbeaver.test.host
            Bundle-Version: 1.0.0
            Require-Bundle: com.dbeaver.test.required,com.dbeaver.test.shared.dependency
            Import-Package: com.dbeaver.test.imported.model

            """);
        Files.writeString(shared.resolve("META-INF/MANIFEST.MF"), """
            Manifest-Version: 1.0
            Bundle-SymbolicName: com.dbeaver.test.shared.dependency
            Bundle-Version: 1.0.0
            Require-Bundle: com.dbeaver.test.transitive

            """);
        Files.writeString(fragment.resolve("META-INF/MANIFEST.MF"), """
            Manifest-Version: 1.0
            Bundle-SymbolicName: com.dbeaver.test.fragment
            Bundle-Version: 1.0.0
            Fragment-Host: com.dbeaver.test.host;bundle-version="[1.0.0,2.0.0)"
            Require-Bundle: com.dbeaver.test.shared.dependency

            """);
        Files.writeString(consumer.resolve("META-INF/MANIFEST.MF"), """
            Manifest-Version: 1.0
            Bundle-SymbolicName: com.dbeaver.test.host.consumer
            Bundle-Version: 1.0.0
            Require-Bundle: com.dbeaver.test.host

            """);
        Files.createDirectories(fragment.resolve("src/test/java"));
        initPaths(host, transitive.getFileName().toString());

        Result result = new Result();
        IMLConfigurationProducer producer = new IMLConfigurationProducer();
        for (Path module : List.of(host, required, imported, shared, transitive, fragment, consumer)) {
            try (var input = Files.newInputStream(module.resolve("META-INF/MANIFEST.MF"))) {
                BundleInfo bundle = ManifestParser.parseManifest(module, null, new Manifest(input));
                result.addBundle(bundle);
                if (module.equals(imported)) {
                    producer.notifyAboutDependency(new Pair<>("com.dbeaver.test.imported.model", null), new Pair<>(bundle, null));
                }
            }
        }
        producer.generateIMLFiles(result, null);

        for (Path dependency : List.of(host, required, imported, shared)) {
            assertModuleDependency(fragment, dependency);
        }
        Document fragmentIml = readIml(fragment);
        assertEquals("5", evaluate(fragmentIml, "count(//orderEntry[@type='module'])"));
        assertEquals("1", evaluate(fragmentIml, """
            count(//orderEntry[@type='module' and @module-name='com.dbeaver.test.transitive'
                and @scope='PROVIDED' and not(@exported)])
            """));
        assertEquals("0", evaluate(fragmentIml, "count(//orderEntry[@scope='TEST'])"));
        assertEquals("1", evaluate(readIml(consumer), "count(//orderEntry[@type='module'])"));
        assertModuleDependency(consumer, host);
        assertEquals("0", evaluate(readIml(host), "count(//orderEntry[@exported])"));
    }

    @Test
    void preservesPackageProvidersRegisteredByParallelProducts() throws Exception {
        Path consumer = createModule("bundles", "com.dbeaver.test.package.consumer", true);
        Path manifestPath = consumer.resolve("META-INF/MANIFEST.MF");
        Files.writeString(manifestPath, """
            Manifest-Version: 1.0
            Bundle-SymbolicName: com.dbeaver.test.package.consumer
            Bundle-Version: 1.0.0
            Import-Package: org.example.shared

            """);
        initPaths(consumer);

        Result result = new Result();
        BundleInfo importer;
        try (var input = Files.newInputStream(manifestPath)) {
            importer = ManifestParser.parseManifest(consumer, null, new Manifest(input));
            result.addBundle(importer);
        }
        Pair<String, VersionRange> packageImport = importer.getImportPackages().iterator().next();
        List<Pair<BundleInfo, Version>> providers = new ArrayList<>();
        for (int i = 0; i < 512; i++) {
            String bundleName = "org.example.provider" + i;
            Manifest manifest = new Manifest();
            manifest.getMainAttributes().putValue("Bundle-SymbolicName", bundleName);
            manifest.getMainAttributes().putValue("Bundle-Version", "1.0.0");
            manifest.getMainAttributes().putValue("Export-Package", "org.example.shared");
            BundleInfo provider = ManifestParser.parseManifest(tempDir.resolve(bundleName + ".jar"), null, manifest);
            result.addBundle(provider);
            providers.add(new Pair<>(provider, null));
        }

        IMLConfigurationProducer producer = new IMLConfigurationProducer();
        try (ForkJoinPool pool = new ForkJoinPool(8)) {
            pool.submit(() -> providers.parallelStream().forEach(provider ->
                producer.notifyAboutDependency(packageImport, provider)
            )).join();
        }
        producer.generateIMLFiles(result, null);

        assertEquals(Integer.toString(providers.size()), evaluate(readIml(consumer),
            "count(//orderEntry[@type='module-library']/library/CLASSES/root)"));
    }

    @Test
    void copiesRelocatedIdeaTemplatesIntoGeneratedIdeaDirectory() throws Exception {
        Path service = createModule("services", "com.dbeaver.test.templates", false);
        Path templates = tempDir.resolve("repository/tools/ide/idea");
        Files.createDirectories(templates.resolve("copyright"));
        Files.writeString(templates.resolve("copyright/DBeaver.xml"), "<component/>");
        Files.writeString(templates.resolve("encodings.xml"), "<project/>");
        Path legacyTemplates = tempDir.resolve("repository/.idea");
        Files.createDirectories(legacyTemplates);
        Files.writeString(legacyTemplates.resolve("misc.xml"), "<project/>");
        Files.writeString(tempDir.resolve("repository/.gitignore"), "target/\n");

        Properties settings = new Properties();
        settings.setProperty("ideaConfigurationFilesPaths",
            "repository/tools/ide/idea;repository/.idea;repository/.gitignore");
        initPaths(service, settings);
        Path workspace = PathsManager.INSTANCE.getImlModulesPath();
        Files.createDirectories(workspace.resolve(".idea"));
        Files.writeString(workspace.resolve(".idea/encodings.xml"), "old encoding");

        new IMLConfigurationProducer().generateImplConfiguration();

        assertEquals("<component/>", Files.readString(workspace.resolve(".idea/copyright/DBeaver.xml")));
        assertEquals("<project/>", Files.readString(workspace.resolve(".idea/encodings.xml")));
        assertEquals("<project/>", Files.readString(workspace.resolve(".idea/misc.xml")));
        assertEquals("target/\n", Files.readString(workspace.resolve(".gitignore")));
        assertTrue(Files.isRegularFile(workspace.resolve(".idea/modules.xml")));
        assertFalse(Files.exists(workspace.resolve("idea")));
    }

    private void initPaths(@NotNull Path service, @NotNull String... testLibraries) throws IOException {
        initPaths(service, new Properties(), testLibraries);
    }

    private void initPaths(
        @NotNull Path service,
        @NotNull Properties settings,
        @NotNull String... testLibraries
    ) throws IOException {
        settings.setProperty("workspaceName", "test-workspace");
        settings.setProperty("bundlesPaths", "repository/bundles");
        settings.setProperty("featuresPaths", "repository/features");
        settings.setProperty("productsPaths", "repository/test.product");
        settings.setProperty("testBundlePaths", "repository/tests");
        settings.setProperty("mavenModules", tempDir.relativize(service).toString());
        settings.putIfAbsent("ideaConfigurationFilesPaths", "repository/.idea");
        if (testLibraries.length > 0) {
            settings.setProperty("testLibraries", String.join(";", testLibraries));
        }
        MavenPomProcessor.expandModuleRoots(settings, tempDir);
        PathsManager.INSTANCE.init(settings, tempDir, tempDir.resolve("workspace/eclipse"));
    }

    private Path createModule(String folder, String name, boolean bundle, String... dependencies) throws IOException {
        Path module = tempDir.resolve("repository").resolve(folder).resolve(name);
        Files.createDirectories(module.resolve("src/main/java"));
        StringBuilder dependencyXml = new StringBuilder();
        for (String dependency : dependencies) {
            dependencyXml.append("""
                <dependency>
                    <groupId>com.dbeaver.test</groupId>
                    <artifactId>%s</artifactId>
                    <version>1.0.0</version>
                </dependency>
                """.formatted(dependency));
        }
        Files.writeString(module.resolve("pom.xml"), """
            <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                    <groupId>com.dbeaver.test</groupId>
                    <artifactId>test-parent</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>%s</artifactId>
                <packaging>%s</packaging>
                <dependencies>%s</dependencies>
            </project>
            """.formatted(name, bundle ? "eclipse-plugin" : "jar", dependencyXml));
        if (bundle) {
            Files.createDirectories(module.resolve("META-INF"));
            Files.writeString(module.resolve("META-INF/MANIFEST.MF"), """
                Manifest-Version: 1.0
                Bundle-ManifestVersion: 2
                Bundle-SymbolicName: %s
                Bundle-Version: 1.0.0
                Bundle-RequiredExecutionEnvironment: JavaSE-21

                """.formatted(name));
            Files.writeString(module.resolve("build.properties"), "source.. = src/main/java/\noutput.. = target/classes/\n");
        }
        return module;
    }

    private void assertModuleDependency(Path module, Path dependency) throws Exception {
        assertEquals("1", evaluate(readIml(module),
            "count(//orderEntry[@type='module' and @module-name='" + dependency.getFileName() + "'])"));
        assertEquals("0", evaluate(readIml(module), "count(//orderEntry[@type='library'])"));
    }

    private void assertModuleListedOnce(Path module) throws Exception {
        Document modules = readXml(PathsManager.INSTANCE.getImlModulesPath().resolve(".idea/modules.xml"));
        assertEquals("1", evaluate(modules,
            "count(//module[@filepath='$PROJECT_DIR$/" + module.getFileName() + ".iml'])"));
    }

    private @NotNull Path imlPath(@NotNull Path module) {
        return PathsManager.INSTANCE.getImlModulesPath().resolve(module.getFileName() + ".iml");
    }

    private Document readIml(Path module) throws Exception {
        return readXml(imlPath(module));
    }

    private Document readXml(Path path) throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path.toFile());
    }

    private String evaluate(Document document, String expression) throws Exception {
        return XPathFactory.newInstance().newXPath().evaluate(expression, document);
    }
}
