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

import com.dbeaver.osgi.dependency.processing.*;
import com.dbeaver.osgi.dependency.processing.inter.IImportListener;
import com.dbeaver.osgi.dependency.processing.p2.P2RepositoryManager;
import com.dbeaver.osgi.dependency.processing.p2.repository.RemoteP2BundleInfo;
import com.dbeaver.osgi.dependency.processing.util.FileUtils;
import com.dbeaver.osgi.dependency.processing.util.Version;
import com.dbeaver.osgi.dependency.processing.util.VersionRange;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.tools.rcplaunchconfig.maven.model.MavenDependency;
import org.jkiss.tools.rcplaunchconfig.maven.processors.MavenAssemblyProcessor;
import org.jkiss.tools.rcplaunchconfig.maven.processors.MavenPomProcessor;
import org.jkiss.tools.rcplaunchconfig.maven.registry.MavenLocalArtifactRegistry;
import org.jkiss.tools.rcplaunchconfig.producers.DevPropertiesProducer;
import org.jkiss.utils.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// TODO this class should be decomposed in the future
public class IMLConfigurationProducer implements IImportListener {
    private static final boolean WSL;

    static {
        WSL = Files.exists(Path.of("/proc/version"))
            && readProcVersion().toLowerCase().contains("microsoft");
    }

    public static final IMLConfigurationProducer INSTANCE = new IMLConfigurationProducer();

    private static final Logger log = LoggerFactory.getLogger(IMLConfigurationProducer.class);
    private static final String TEST_FOLDER = "src/test/java";
    private static final String[] RESOURCE_FOLDERS = new String[]{"src/main/resources", "src/test/resources"};


    private static final Map<String, String> eclipseToIdeaJavaMappings = Map.of(
            "JavaSE-8", "JDK_8",
            "JavaSE-11", "JDK_11",
            "JavaSE-17", "JDK_17",
            "JavaSE-21", "JDK_21",
            "JavaSE-24", "JDK_24",
            "JavaSE-25", "JDK_25"
    );
    private final Map<Pair<String, VersionRange>, Set<Pair<BundleInfo, Version>>> bundlePackageImports = new ConcurrentHashMap<>();

    // products are generated in parallel and every maven artifact goes through this set
    private final Set<String> generatedLibraries = ConcurrentHashMap.newKeySet();
    private final Set<Path> referencedMavenModules = ConcurrentHashMap.newKeySet();
    private final Map<Path, List<MavenDependency>> bundleMavenDependencies = new ConcurrentHashMap<>();
    private boolean mavenArtifactsCollected;
    private final Set<Path> rootModules = new LinkedHashSet<>();
    private final Set<ModuleInfo> modules = Collections.synchronizedSet(new LinkedHashSet<>());

    private final Set<Path> createdModules = new LinkedHashSet<>();
    private final Map<Path, LongAdder> configReads = new ConcurrentHashMap<>();
    private final Map<Path, LongAdder> configWrites = new ConcurrentHashMap<>();

    private final Lock lock = new ReentrantLock();

    private final Map<Path, Result> products = Collections.synchronizedMap(new LinkedHashMap<>());

    /**
     * Generates IML configuration from the result
     *
     * @param result      result of dependency resolving
     * @param productPath path to product file
     * @throws IOException file access error
     */
    public void generateIMLFiles(@NotNull Result result, @Nullable Path productPath) throws IOException {
        log.info("\t- Generating IML configuration " + productPath);
        collectMavenArtifacts();
        // Bundles
        List<ModuleInfo> modules = new ArrayList<>();
        for (Set<BundleInfo> value : result.getBundlesByNames().values()) {
            for (BundleInfo bundleInfo : value) {
                if (DevPropertiesProducer.isBundleAcceptable(bundleInfo.getBundleName())) {
                    if (bundleInfo.getPath() != null) {
                        MavenPomProcessor.collectArtifacts(bundleInfo.getPath());
                    }
                }
            }
        }

        for (Set<BundleInfo> bundles : result.getBundlesByNames().values()) {
            for (BundleInfo bundleInfo : bundles) {
                if (this.modules.contains(bundleInfo)) {
                    continue;
                }
                if (DevPropertiesProducer.isBundleAcceptable(bundleInfo.getBundleName())) {
                    String moduleConfig = generateIMLBundleConfig(bundleInfo, result);
                    if (moduleConfig != null) {
                        modules.add(bundleInfo);
                        Path imlFilePath = getImlModulePath(bundleInfo);
                        createConfigFile(imlFilePath, moduleConfig);
                    }
                }
            }
        }

        // Features
        for (FeatureInfo featureInfo : result.getResolvedFeatures().values()) {
            if (DevPropertiesProducer.isBundleAcceptable(featureInfo.getFeatureName())) {
                String moduleConfig = generateIMLFeatureConfig(featureInfo);
                if (moduleConfig != null) {
                    modules.add(featureInfo);
                    Path imlFilePath = getImlModulePath(featureInfo);
                    createConfigFile(imlFilePath, moduleConfig);
                }
            }
        }


        if (productPath != null) {
            products.put(productPath, result);
        }
        log.info(modules.size() + " module IML configs associated for " + result.getProductName());
        this.modules.addAll(modules);
    }

    private synchronized void collectMavenArtifacts() throws IOException {
        if (mavenArtifactsCollected) {
            return;
        }
        // Maven dependencies can refer to local bundles absent from every product's OSGi graph.
        Set<Path> artifactPaths = new LinkedHashSet<>();
        for (Path location : Stream.concat(
            PathsManager.INSTANCE.getBundlesLocations().stream(),
            PathsManager.INSTANCE.getTestBundlesPaths().stream()
        ).distinct().toList()) {
            if (Files.isDirectory(location)) {
                try (Stream<Path> children = Files.list(location)) {
                    children.filter(path -> Files.isRegularFile(path.resolve("pom.xml"))).forEach(artifactPaths::add);
                }
            }
        }
        if (PathsManager.INSTANCE.getMavenModules() != null) {
            artifactPaths.addAll(PathsManager.INSTANCE.getMavenModules());
        }
        artifactPaths.forEach(MavenPomProcessor::collectArtifacts);
        mavenArtifactsCollected = true;
    }

    @NotNull
    private Set<? extends Path> generateMavenModules() throws IOException {
        collectMavenArtifacts();
        if (PathsManager.INSTANCE.getMavenModules() != null) {
            referencedMavenModules.addAll(PathsManager.INSTANCE.getMavenModules());
        }
        Set<Path> rootModules = new LinkedHashSet<>();
        Path imlModuleRoot = PathsManager.INSTANCE.getImlModulesPath();
        while (true) {
            Set<Path> pendingModules = referencedMavenModules.stream()
                .filter(Files::isDirectory)
                .filter(path -> !createdModules.contains(imlModuleRoot.resolve(path.getFileName() + ".iml")))
                .collect(Collectors.toCollection(LinkedHashSet::new));
            if (pendingModules.isEmpty()) {
                return rootModules;
            }
            // Generating a module can discover further local Maven dependencies.
            createModules(pendingModules, imlModuleRoot, rootModules, true);
        }
    }

    /**
     * Generates workspace configuration files
     * and transfers existing workspace files from designated folder
     *
     * @throws IOException issue during configuration creation/transfer
     */
    public void generateImplConfiguration() throws IOException {
        // Finalize the workspace only after all parallel product generation has completed.
        rootModules.addAll(generateRootModules());
        rootModules.addAll(generateMavenModules());
        String modulesConfig = generateModulesConfig();
        createConfigFile(getImplModuleConfigPath(), modulesConfig);
        createRunConfiguration();
        processAdditionalConfigFiles();
        Path vcsConfiguration = getIdeaConfigsPath().resolve("vcs.xml");
        if (Files.exists(vcsConfiguration)) {
            DBeaverWorkspacePatcher.patchVcsMappings(
                vcsConfiguration,
                PathsManager.INSTANCE.getImlModulesPath(),
                PathsManager.INSTANCE.getModulesRoots()
            );
        }
        log.info("IML config files read: {}, written: {} ({} unique)",
            configReads.values().stream().mapToLong(LongAdder::sum).sum(),
            configWrites.values().stream().mapToLong(LongAdder::sum).sum(), configWrites.size());
        configWrites.forEach((path, count) -> log.debug("IML config writes: {} {}", count.sum(), path));
        configReads.forEach((path, count) -> log.debug("IML config reads: {} {}", count.sum(), path));
    }

    /**
     * Adds default configuration parameters for the workspace
     */
    public void patchWorkspaceParameters() {
        Path workspace = getIdeaConfigsPath().resolve("workspace.xml");
        if (Files.exists(workspace)) {
            DBeaverWorkspacePatcher.patchWorkspace(workspace);
        }
    }

    private void processAdditionalConfigFiles() throws IOException {
        List<Path> ideaConfigurationFiles = PathsManager.INSTANCE.getIdeaConfigurationFiles();
        if (ideaConfigurationFiles != null) {
            for (Path ideaConfigurationFile : ideaConfigurationFiles) {

                Path newLocationRoot = PathsManager.INSTANCE.getImlModulesPath();
                Path oldLocation = PathsManager.INSTANCE.getProjectsFolderPath().relativize(ideaConfigurationFile);
                Path oldLocationRoot = oldLocation;
                while (oldLocationRoot.getParent() != null) {
                    oldLocationRoot = oldLocationRoot.getParent();
                }
                Path file = newLocationRoot.resolve(oldLocationRoot.relativize(oldLocation));
                if (ideaConfigurationFile.toFile().isDirectory()) {
                    if ("idea".equals(ideaConfigurationFile.getFileName().toString())) {
                        copyIdeaTemplates(ideaConfigurationFile);
                    } else {
                        FileUtils.copyFolder(ideaConfigurationFile, PathsManager.INSTANCE.getImlModulesPath(), true);
                    }
                } else {
                    Files.copy(ideaConfigurationFile, file, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void copyIdeaTemplates(@NotNull Path templates) throws IOException {
        // Keep shared templates outside .idea while retaining IDEA's required workspace layout.
        try (Stream<Path> paths = Files.walk(templates)) {
            for (Path source : paths.toList()) {
                Path destination = getIdeaConfigsPath().resolve(templates.relativize(source));
                if (Files.isDirectory(source)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void createRunConfiguration() throws IOException {
        for (Map.Entry<Path, Result> pathPairEntry : products.entrySet()) {
            String config =
                generateLaunchConfig(
                    pathPairEntry.getKey(),
                    pathPairEntry.getValue()
                );
            String name = pathPairEntry.getValue().getProductName().replace(" ", "_");
            Path configFile = getXMLRunConfigurationPath()
                .resolve("RUN_" + name + ".xml");
            if (Files.exists(configFile) && !Files.readString(configFile).toLowerCase().contains("foldername=\"generated\"")) {
                configFile = configFile.getParent().resolve(name + "_generated" + ".xml");
            }
            createConfigFile(configFile, config);
        }
    }

    private String generateLaunchConfig(Path productPath, Result result) {
        StringBuilder config = new StringBuilder();
        config.append("<component name=\"ProjectRunConfigurationManager\">\n");
        config.append(
            "  <configuration default=\"false\" name=\"Run %s\" type=\"Application\" folderName=\"Generated\" factoryName=\"Application\">\n"
                .formatted(result.getProductName()));
        config.append("    <option name=\"ALTERNATIVE_JRE_PATH\" value=\"BUNDLED\" />\n");
        config.append("    <option name=\"ALTERNATIVE_JRE_PATH_ENABLED\" value=\"true\" />\n");
        config.append("    <option name=\"MAIN_CLASS_NAME\" value=\"org.jkiss.dbeaver.launcher.DBeaverLauncher\" />\n");
        config.append("    <module name=\"org.jkiss.dbeaver.launcher\" />\n");
        buildProgramParameters(config, productPath, result);
        config.append("    <option name=\"VM_PARAMETERS\" value=\"");
        if (result.getArguments().getVmARGS() != null) {
            for (String programARG : result.getArguments().getVmARGS()) {
                config.append(programARG).append(" ");
            }
        }
        appendVMParameters(config, result.getProductUID(), productPath);
        if (isMacOS()) {
            if (result.getArguments().getVmARGSMac() != null) {
                for (String s : result.getArguments().getVmARGSMac()) {
                    config.append(s).append(" ");
                }
            }
        }
        config.append("\"/>\n");
        Map<String, String> associatedParameters = PathsManager.INSTANCE.getAssociatedEnvParameters(result.getProductUID());
        if (associatedParameters != null) {
            config.append("    <envs>").append("\n");
            for (Map.Entry<String, String> parameterEntry : associatedParameters.entrySet()) {
                config.append("     <env name=\"%s\" value=\"%s\" />\n".formatted(parameterEntry.getKey(), parameterEntry.getValue()));
            }
            config.append("    </envs>").append("\n");
        }
        config.append("    <option name=\"WORKING_DIRECTORY\" value=").append(result.getWorkDir() != null ? "\""
            + getWorkingDirectory(result.getWorkDir()) + "\"" : "\"$MODULE_WORKING_DIR$\"").append("/>\n");
        config.append("    <shortenClasspath name=\"ARGS_FILE\" />\n");
        Set<String> runBeforeConfigs = PathsManager.INSTANCE.getRunBeforeConfigs(result.getProductUID());
        if (runBeforeConfigs != null && !runBeforeConfigs.isEmpty()) {
            config.append("    <method v=\"2\">\n");
            for (String runBeforeConfig : runBeforeConfigs) {
                config.append(
                    ("      <option name=\"RunConfigurationTask\" enabled=\"true\""
                        + " run_configuration_name=\"%s\" run_configuration_type=\"MavenRunConfiguration\"/>\n").formatted(
                        runBeforeConfig));
            }
            config.append("    </method>\n");
        } else {
            config.append("    <method v=\"2\" />\n");
        }
        config.append("  </configuration>\n")
            .append("</component>");
        return config.toString();
    }

    static void appendVMParameters(@NotNull StringBuilder config, @Nullable String uid, @NotNull Path productPath) {
        // Server and test product descriptors can share a UID.
        Map<String, String> parameters = new LinkedHashMap<>();
        for (String key : Arrays.asList(uid, productPath.getFileName().toString())) {
            var associated = PathsManager.INSTANCE.getAssociatedVMParameters(key);
            if (associated != null) {
                parameters.putAll(associated);
            }
        }
        parameters.forEach((key, value) -> {
            if ("javaagent".equals(key)) {
                config.append("&quot;-javaagent:").append(value).append("&quot; ");
            } else {
                config.append("-").append(key).append("=").append(value).append(" ");
            }
        });
    }

    private void buildProgramParameters(StringBuilder config, Path productPath, Result result) {
        config.append("    <option name=\"PROGRAM_PARAMETERS\" value=\"-name ");
        config.append(result.getProductName()).append(" ");
        Path customData = PathsManager.INSTANCE.getOverridenDataFolderLocation(result.getProductUID());
        if (PathsManager.INSTANCE.getOverridenDataFolderLocation(result.getProductUID()) != null) {
            config.append("-data &quot;");
            config.append(getFormattedRelativePath(customData, false, true, true)).append("&quot; ");
        }
        config.append("-product ");
        config.append(result.getProductId()).append(" ");
        config.append("-configuration &quot;");
        config.append(getFormattedRelativePath(productPath, false, true, true)).append("&quot; ");
        config.append("-dev &quot;");
        config.append(getFormattedRelativePath(productPath, false, true, true)).append("/dev.properties").append("&quot; ");
        config.append("-consoleLog ").append(isMacOS() ? "-nosplash " : "-showsplash ");
        config.append("-launcher &quot;").append(System.getenv("JAVA_HOME")).append("/bin/java&quot; ");
        if (result.getArguments().getProgramARGS() != null) {
            for (String programARG : result.getArguments().getProgramARGS()) {
                config.append(programARG).append(" ");
            }
        }
        if (isMacOS()) {
            if (result.getArguments().getGetProgramARGSMacOS() != null) {
                for (String s : result.getArguments().getGetProgramARGSMacOS()) {
                    config.append(s).append(" ");
                }
            }
        }
        config.append("-vmargs ");
        config.append("-Xmx4096M ");
        config.append("\"/>\n");
    }

    private Set<Path> generateRootModules() throws IOException {
        Set<Path> presentModules = PathsManager.INSTANCE.getModulesRoots()
            .stream()
            .filter(it -> it.toFile().exists())
            .collect(Collectors.toSet());
        Set<Path> rootModules = new LinkedHashSet<>();
        Path imlModuleRoot = PathsManager.INSTANCE.getImlModulesPath();
        Path rootIml = imlModuleRoot.resolve(imlModuleRoot.getFileName() + ".iml");
        createModules(presentModules, imlModuleRoot, rootModules, false);
        createConfigFile(rootIml, generateImlRepositoryRootModule(imlModuleRoot));
        rootModules.add(rootIml);
        return rootModules;
    }

    private void createModules(Set<Path> presentModules, Path imlModuleRoot, Set<Path> rootModules, boolean isMaven) throws IOException {
        for (Path presentModule : presentModules) {
            String rootModuleConfig = generateNonOSGIModule(presentModule, isMaven);
            Path rootIml = imlModuleRoot.resolve(presentModule.getFileName() + ".iml");

            rootModules.add(rootIml);
            createConfigFile(rootIml, rootModuleConfig);
        }
    }

    private static boolean isMacOS() {
        String osName = System.getProperty("os.name").toLowerCase();
        return osName.contains("mac");
    }

    private static @NotNull String getWorkingDirectory(@NotNull String path) {
        return WSL ? formatIdeaPath(path) : path;
    }

    private static @NotNull String readProcVersion() {
        try {
            return Files.readString(Path.of("/proc/version"));
        } catch (IOException e) {
            return "";
        }
    }

    private @NotNull String generateImlRepositoryRootModule(@NotNull Path imlRoot) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<module type=\"WEB_MODULE\" version=\"4\">\n" +
            "  <component name=\"NewModuleRootManager\" inherit-compiler-output=\"true\">\n" +
            "    <exclude-output />\n" +
            "    <content url=\"file://$MODULE_DIR$/../" + imlRoot.getFileName() + "\" />\n" +
            "    <orderEntry type=\"inheritedJdk\" />\n" +
            "    <orderEntry type=\"sourceFolder\" forTests=\"false\" />\n" +
            "  </component>\n" +
            "</module>";
    }

    private void appendSource(
        @NotNull StringBuilder sb,
        @NotNull Path module,
        String relativePath,
        boolean isTest,
        @Nullable String type
    ) {
        Path p = module.resolve(relativePath);
        if (!Files.isDirectory(p)) {
            log.debug("Source folder {} not found, skipping", p);
            return;
        }

        sb.append("        <sourceFolder url=\"")
            .append(getFormattedRelativePath(p, false, false))
            .append("\"");

        sb.append(" isTestSource=\"").append(isTest).append("\"");

        if (type != null) {
            sb.append(" type=\"").append(type).append("\"");
        }

        sb.append(" />\n");
    }

    private boolean hasMavenMainSources(@NotNull Path module) {
        return Files.isDirectory(module.resolve("src/main/java"))
            || Files.isDirectory(module.resolve("src/main/resources"));
    }

    private String generateNonOSGIModule(@NotNull Path presentModule, boolean isMaven) throws IOException {
        StringBuilder productExcludesAndIncludes = new StringBuilder();
        Map<Path, String> productsPathsAndWorkDirs = PathsManager.INSTANCE.getProductsPathsAndWorkDirs();
        if (isMaven) {
            if (hasMavenMainSources(presentModule)) {
                appendSource(productExcludesAndIncludes, presentModule, "src/main/java", false, null);
                appendSource(productExcludesAndIncludes, presentModule, "src/main/resources", false, "java-resource");
                appendSource(productExcludesAndIncludes, presentModule, "src/test/java", true, null);
                appendSource(productExcludesAndIncludes, presentModule, "src/test/resources", true, "java-test-resource");
            } else {
                appendSource(productExcludesAndIncludes, presentModule, "src", false, null);
            }

            productExcludesAndIncludes.append("        <excludeFolder url=\"")
                .append(getFormattedRelativePath(presentModule.resolve("target"), false, false)).append("\"/>").append("\n");
        }
        for (Path productConfigPath : productsPathsAndWorkDirs.keySet()) {
            if (productConfigPath.startsWith(presentModule)) {
                productExcludesAndIncludes.append("        <excludeFolder url=\"")
                    .append(getFormattedRelativePath(presentModule, false, false))
                    .append("/").append(presentModule.relativize(productConfigPath.getParent()).toString().replace("\\", "/"))
                    .append("/target\"/>\n");
            }
        }
        for (Path excludePath : PathsManager.INSTANCE.getExcludePaths()) {
            if (excludePath.startsWith(presentModule)) {
                productExcludesAndIncludes.append("        <excludeFolder url=\"")
                    .append(getFormattedRelativePath(presentModule, false, false))
                    .append("/").append(presentModule.relativize(excludePath).toString().replace("\\", "/"))
                    .append("\"/>\n");
            }
        }

        for (Path additionalRepositoriesPath : PathsManager.INSTANCE.getAdditionalRepositoriesPaths()) {
            try (Stream<Path> stream = Files.walk(additionalRepositoriesPath, 2)) {
                List<Path> categoryXMLS = stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().equals("category.xml"))
                    .toList();
                for (Path categoryXML : categoryXMLS) {
                    if (categoryXML.getParent().startsWith(presentModule)) {
                        productExcludesAndIncludes.append("        <excludeFolder url=\"")
                            .append(getFormattedRelativePath(presentModule, false, false))
                            .append("/").append(presentModule.relativize(categoryXML.getParent())
                                .resolve("target")
                                .toString()
                                .replace("\\", "/"))
                            .append("\"/>\n");
                    }
                }
            }
        }
        if (isMaven) {
            StringBuilder moduleImports = new StringBuilder();
            appendMavenDependencies(presentModule, moduleImports);
            String languageLevel = MavenPomProcessor.getJavaLanguageLevel(presentModule);
            return new StringBuilder().append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<module type=\"JAVA_MODULE\" version=\"4\">\n")
                .append("  <component name=\"NewModuleRootManager\" inherit-compiler-output=\"false\"")
                .append(languageLevel == null ? "" : " LANGUAGE_LEVEL=\"" + languageLevel + "\"")
                .append(">\n")
                .append("  <exclude-output/>\n")
                .append("  <output url=\"")
                .append(getFormattedRelativePath(presentModule.resolve("target/classes"), false, false))
                .append("\"/>").append("\n")
                .append("  <output-test url=\"")
                .append(getFormattedRelativePath(presentModule.resolve("target/test-classes"), false, false))
                .append("\"/>").append("\n")
                .append("  <content url=\"").append(getFormattedRelativePath(presentModule, false, false)).append("\">\n")
                .append(productExcludesAndIncludes)
                .append("  </content>\n").append(moduleImports)
                .append("  <orderEntry type=\"inheritedJdk\" />\n")
                .append("  <orderEntry type=\"sourceFolder\" forTests=\"false\" />\n").append("  </component>\n").append("</module>")
                .toString();
        } else {
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<module type=\"JAVA_MODULE\" version=\"4\">\n" +
                "  <component name=\"NewModuleRootManager\">\n" +
                "    <output url=\"file://$MODULE_DIR$/target/classes\" />\n" +
                "    <output-test url=\"file://$MODULE_DIR$/target/classes\" />\n" +
                "    <content url =\"" + getFormattedRelativePath(presentModule, false, false) + "\">\n" +
                productExcludesAndIncludes +
                "\n" +
                "    </content>\n" +
                "    <orderEntry type=\"inheritedJdk\" />\n" +
                "    <orderEntry type=\"sourceFolder\" forTests=\"false\" />\n" +
                "  </component>\n" +
                "</module>";
        }
    }

    /**
     * Add imported by package bundle to the list
     */
    @Override
    public void notifyAboutDependency(@NotNull Pair<String, VersionRange> packageName, @NotNull Pair<BundleInfo, Version> bundleInfo) {
        // Products register providers in parallel; IML generation reads these sets after discovery finishes.
        bundlePackageImports.compute(packageName, (key, providers) -> {
            if (providers == null) {
                providers = new LinkedHashSet<>();
            }
            providers.add(bundleInfo);
            return providers;
        });
    }

    private void createConfigFile(@NotNull Path configPath, @NotNull String libraryConfig) throws IOException {
        lock.lock();
        try {
            if (createdModules.contains(configPath)) {
                return;
            }
            Files.createDirectories(configPath.getParent());
            boolean exists = Files.exists(configPath);
            if (exists) {
                configReads.computeIfAbsent(configPath, ignored -> new LongAdder()).increment();
            }
            if (!exists || !Files.readString(configPath).equals(libraryConfig)) {
                Files.writeString(configPath, libraryConfig);
                configWrites.computeIfAbsent(configPath, ignored -> new LongAdder()).increment();
            }
            createdModules.add(configPath);
        } finally {
            lock.unlock();
        }
    }

    private String generateModulesConfig() throws IOException {
        StringBuilder builder = new StringBuilder();
        builder.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        builder.append("<project version=\"4\">\n");
        builder.append("  <component name=\"ProjectModuleManager\">\n");
        builder.append("    <modules>\n");
        // Different products can describe the same module with different bundle or feature objects.
        Set<String> moduleFiles = new LinkedHashSet<>();
        for (Path rootModule : rootModules) {
            moduleFiles.add(rootModule.getFileName().toString());
        }
        for (ModuleInfo module : modules) {
            moduleFiles.add(module.getModuleName() + ".iml");
        }
        for (String moduleFile : moduleFiles) {
            builder.append("      <module fileurl=\"file://$PROJECT_DIR$/")
                .append(moduleFile).append("\" filepath=\"$PROJECT_DIR$/")
                .append(moduleFile).append("\"/>\n");
        }
        processAdditionalIMLModules(builder);
        builder.append("    </modules>\n");
        builder.append("  </component>\n");
        builder.append("</project>");
        return builder.toString();
    }

    private void processAdditionalIMLModules(StringBuilder builder) throws IOException {
        List<Path> additionalIMlModules = PathsManager.INSTANCE.getAdditionalIMlModules();
        if (additionalIMlModules == null) {
            return;
        }
        Path imlModulesPath = PathsManager.INSTANCE.getImlModulesPath();
        for (Path additionalIMlModule : additionalIMlModules) {
            processModulePath(builder, additionalIMlModule, imlModulesPath);
        }
    }

    private void processModulePath(
        StringBuilder builder,
        Path sourceFile,
        Path imlModulesPath
    ) throws IOException {
        if (sourceFile.toFile().isDirectory()) {
            try (Stream<Path> walk = Files.walk(sourceFile)) {
                for (Path path : walk.toList()) {
                    Path destination = Paths.get(imlModulesPath.resolve(sourceFile.getFileName()).toString(), path.toString()
                        .substring(sourceFile.toString().length()));
                    try {
                        Files.copy(
                            path,
                            destination,
                            StandardCopyOption.REPLACE_EXISTING
                        );
                    } catch (DirectoryNotEmptyException | FileAlreadyExistsException ignore) {
                        // No need to bother with that we replace all data
                    } catch (IOException e) {
                        log.error("Error transferring data", e);
                    }
                    if (!path.toFile().isDirectory()) {
                        builder.append("      <module fileurl=\"file://$PROJECT_DIR$/")
                            .append(imlModulesPath.relativize(destination).toString().replace("\\", "/"))
                            .append("\"")
                            .append(" filepath=\"$PROJECT_DIR$/")
                            .append(imlModulesPath.relativize(destination).toString().replace("\\", "/")).append("\"/>\n");
                    }
                }
            }
        } else {
            Path fileName = sourceFile.getFileName();
            Files.copy(sourceFile, imlModulesPath.resolve(fileName), StandardCopyOption.REPLACE_EXISTING);
            builder.append("      <module fileurl=\"file://$PROJECT_DIR$/")
                .append(fileName).append("\"").append(" filepath=\"$PROJECT_DIR$/")
                .append(fileName).append("\"/>\n");
        }
    }

    private void appendLibraryInfo(
        @NotNull StringBuilder builder,
        @NotNull BundleInfo bundleInfo,
        @NotNull Result result,
        @NotNull Set<Pair<String, Version>> resolvedBundles,
        boolean isLibrary) {
        resolvedBundles.add(new Pair<>(bundleInfo.getBundleName(), new Version(bundleInfo.getBundleVersion())));
        if (bundleInfo.getPath() == null) {
            log.error("Error appending library info to non existing module {}, should not happen", bundleInfo.getBundleName());
            return;
        }
        if (bundleInfo.getPath().toFile().isDirectory()) {
            List<String> classpathLibs = bundleInfo.getClasspathLibs();
            if (!classpathLibs.isEmpty()) {
                for (String classpathLib : classpathLibs) {
                    appendClasspathLib(builder, bundleInfo, classpathLib, isLibrary);
                }
            } else {
                builder.append("      <root url=\"").append(getFormattedRelativePath(
                    bundleInfo.getPath(),
                    false,
                    isLibrary
                )).append("\"/>\n");
            }
        } else {
            builder.append("      <root url=\"").append(getFormattedRelativePath(bundleInfo.getPath(), true, isLibrary)).append("\"/>\n");
        }
        for (BundleInfo fragment : bundleInfo.getFragments()) {
            appendLibraryInfo(builder, fragment, result, resolvedBundles, isLibrary);
        }
        if (!bundleInfo.getReexportedBundles().isEmpty()) {
            for (String reexportedBundle : bundleInfo.getReexportedBundles()) {
                Set<BundleInfo> bundlesByName = result.getBundlesByName(reexportedBundle);
                Optional<Pair<String, VersionRange>> bundleRequirements = bundleInfo.getRequireBundles()
                    .stream()
                    .filter(it -> it.getFirst().equals(reexportedBundle))
                    .findFirst();
                if (bundleRequirements.isEmpty() || bundlesByName == null) {
                    log.warn("Missing reexported bundle " + reexportedBundle);
                    continue;
                }
                BundleInfo suitableBundle = getLatestBundle(bundlesByName.stream().filter(
                    it -> VersionRange.isVersionsCompatible(
                        bundleRequirements.get().getSecond(),
                        new Version(it.getBundleVersion())
                    )
                ).toList()).orElseThrow();
                appendLibraryInfo(builder, suitableBundle, result, resolvedBundles, isLibrary);
            }
            for (Pair<String, VersionRange> importPackage : bundleInfo.getImportPackages()) {
                if (bundlePackageImports.get(importPackage) != null) {
                    if (importPackage.getSecond() != null) {
                        List<Pair<BundleInfo, Version>> bundleInfos = new ArrayList<>(bundlePackageImports.get(
                            importPackage));
                        bundleInfos.sort(Comparator.comparing(
                            Pair::getSecond,
                            Comparator.nullsLast(Comparator.naturalOrder())
                        ));
                        boolean alreadyResolved = false;
                        for (int i = bundleInfos.size() - 1; i >= 0; i--) {
                            Pair<BundleInfo, Version> info = bundleInfos.get(i);
                            if (resolvedBundles.contains(info)) {
                                alreadyResolved = true;
                                break;
                            }
                        }
                        if (!alreadyResolved) {
                            appendLibraryInfo(
                                builder,
                                bundleInfos.getFirst().getFirst(),
                                result,
                                resolvedBundles,
                                isLibrary
                            );
                        }
                    } else {
                        for (Pair<BundleInfo, Version> bundleInfoVersionPair : bundlePackageImports.get(importPackage)) {
                            appendLibraryInfo(
                                builder,
                                bundleInfoVersionPair.getFirst(),
                                result,
                                resolvedBundles,
                                isLibrary
                            );
                        }
                    }
                }
            }
        }
    }

    private void appendClasspathLib(@NotNull StringBuilder builder,
                                    @NotNull BundleInfo bundleInfo,
                                    @NotNull String classpathLib,
                                    boolean isLibrary) {
        if (bundleInfo.getPath() == null) {
            log.error("Error appending classpath to non-existing module, should not happen");
            return;
        }
        Path jar = bundleInfo.getPath().resolve(classpathLib);
        if (!Files.isRegularFile(jar) && classpathLib.startsWith("lib/") && classpathLib.endsWith(".jar")) {
            List<MavenDependency> dependencies = bundleMavenDependencies.computeIfAbsent(
                bundleInfo.getPath(), MavenPomProcessor::processDependencies
            );
            try {
                MavenAssemblyProcessor.prepare(bundleInfo.getPath(), dependencies);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            if (!Files.isRegularFile(jar)) {
                Path resolved = findMavenClasspathJar(classpathLib, dependencies);
                if (resolved != null) {
                    try {
                        Files.createDirectories(jar.getParent());
                        Files.copy(resolved, jar, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                } else {
                    log.warn("Missing bundle classpath library {} in {}", classpathLib, bundleInfo.getPath());
                }
            }
        }
        builder.append("      <root url=\"")
            .append(getFormattedRelativePath(jar, true, isLibrary))
            .append("\"/>\n");
    }

    @Nullable
    static Path findMavenClasspathJar(@NotNull String classpathLib, @NotNull List<MavenDependency> dependencies) {
        String artifactName = classpathLib.substring("lib/".length(), classpathLib.length() - ".jar".length());
        for (MavenDependency dependency : dependencies) {
            if (artifactName.equals(dependency.name())) {
                Path jar = MavenLocalArtifactRegistry.INSTANCE.getDowloadedDependencyPath(dependency);
                if (jar != null && Files.isRegularFile(jar)) {
                    return jar;
                }
            }
        }
        return null;
    }

    private @NotNull String getFormattedRelativePath(@NotNull Path pathToFormat,
                                                     boolean jar,
                                                     boolean useProjectDir,
                                                     boolean launchConfig) {
        String type = jar ? "jar:" : "file:";
        if (launchConfig && WSL) {
            return type + formatIdeaPath(pathToFormat.toAbsolutePath().normalize().toString()) + (jar ? "!/" : "");
        }
        if (!launchConfig) {
            type += "//";
        }
        String prefix = type + (useProjectDir ? "$PROJECT_DIR$/../../" : "$MODULE_DIR$/../../");
        return prefix + getRelativizedPath(pathToFormat).toString().replace("\\", "/") + (jar ? "!/" : "");
    }

    private @NotNull String getFormattedRelativePath(@NotNull Path pathToFormat, boolean jar, boolean useProjectDir) {
        return getFormattedRelativePath(pathToFormat, jar, useProjectDir, false);
    }

    private static @NotNull String formatIdeaPath(@NotNull String path) {
        return path.replace('\\', '/');
    }

    private String getFormattedRelativeMavenPath(@NotNull Path pathToFormat) {
        String type = "jar:";
        String prefix = type + "//$MAVEN_REPOSITORY$/";
        return prefix + getRelativizeMavenPath(pathToFormat).toString().replace("\\", "/") + ("!/");
    }

    @NotNull
    private Path getRelativizeMavenPath(@NotNull Path bundlePath) {
        return getMavenRepositoryPath().relativize(bundlePath);
    }

    @NotNull
    private Path getRelativizedPath(@NotNull Path bundlePath) {
        return PathsManager.INSTANCE.getEclipsePath().getParent().getParent().relativize(bundlePath);
    }

    @Nullable
    private String generateIMLBundleConfig(@NotNull BundleInfo bundleInfo, @NotNull Result result) throws IOException {
        if (bundleInfo.getPath() == null) {
            log.warn("Bundle doesn't contain any data");
            return null;
        }
        if (Files.isRegularFile(bundleInfo.getPath().resolve("descriptor.xml"))) {
            MavenAssemblyProcessor.prepare(bundleInfo.getPath(), bundleMavenDependencies.computeIfAbsent(
                bundleInfo.getPath(), MavenPomProcessor::processDependencies
            ));
        }
        StringBuilder builder = new StringBuilder();
        builder.append("<module type=\"JAVA_MODULE\" version=\"4\">\n");
        String requiredJava = null;
        if (bundleInfo.getRequiredJava() != null) {
            requiredJava = eclipseToIdeaJavaMappings.get(bundleInfo.getRequiredJava());
        }
        builder.append(" <component name=\"NewModuleRootManager\" inherit-compiler-output=\"false\"");
        if (requiredJava != null) {
            builder.append(" LANGUAGE_LEVEL=\"").append(requiredJava).append("\"");
        }
        builder.append(">\n");
        Properties properties = readBuildConfiguration(bundleInfo.getPath());
        List<String> outputs = properties.get("output..") != null ? List.of(((String) properties.get("output..")).split(",")) : List.of();
        if (!outputs.isEmpty()) {
            builder.append("  <output url=\"")
                .append(getFormattedRelativePath(bundleInfo.getPath().resolve(outputs.getFirst()), false, false))
                .append("\"/>").append("\n");
            builder.append("  <output-test url=\"")
                .append(getFormattedRelativePath(bundleInfo.getPath().resolve("target/test-classes"), false, false))
                .append("\"/>").append("\n");
        }
        builder.append("  <exclude-output/>").append("\n");
        List<String> sources = properties.get("source..") != null ? List.of(((String) properties.get("source..")).split(",")) : List.of();
        boolean hasContent = !sources.isEmpty() && !sources.getFirst().isEmpty();

        if (hasContent) {
            builder.append("  <content url=\"").append(getFormattedRelativePath(bundleInfo.getPath(), false, false)).append("\">")
                .append("\n");
            for (String source : sources) {
                // A bundle may reuse another bundle's sources (e.g. the MongoDB legacy variants).
                // IDEA can assign a source directory to only one module; let its owning module compile it.
                if (!bundleInfo.getPath().resolve(source).toAbsolutePath().normalize()
                    .startsWith(bundleInfo.getPath().toAbsolutePath().normalize())) {
                    log.info("Skipping external source folder {} in {}", source, bundleInfo.getBundleName());
                    continue;
                }
                builder.append("   <sourceFolder url=\"")
                    .append(getFormattedRelativePath(bundleInfo.getPath().resolve(source), false, false))
                    .append("\"/>").append("\n");
            }
            builder.append("   <excludeFolder url=\"")
                .append(getFormattedRelativePath(bundleInfo.getPath().resolve("target"), false, false))
                .append("\"/>").append("\n");

            for (String output : outputs) {
                builder.append("   <excludeFolder url=\"")
                    .append(getFormattedRelativePath(bundleInfo.getPath().resolve(output), false, false))
                    .append("\"/>").append("\n");
            }
            if (bundleInfo.getPath() != null) {
                appendTestSources(bundleInfo.getPath(), builder);
            }
            if (bundleInfo.getPath() != null) {
                appendResourceSources(bundleInfo.getPath(), builder);
            }
            builder.append("  </content>").append("\n");
        }
        builder.append("  <orderEntry type=\"inheritedJdk\" />").append("\n");
        builder.append("  <orderEntry type=\"sourceFolder\" forTests=\"false\" />").append("\n");
        LinkedHashSet<Pair<String, Version>> resolvedBundles = new LinkedHashSet<>();
        appendBundleDependencies(bundleInfo, builder, result, resolvedBundles);
        Collection<Path> mavenModules = PathsManager.INSTANCE.getMavenModules();
        boolean useFallbackTestLibraries = false;
        if (mavenModules != null && mavenModules.contains(bundleInfo.getPath())) {
            // Explicitly configured hybrid modules need their compile-time Maven dependencies
            // even when they have already been discovered as OSGi bundles.
            List<MavenDependency> dependencies = MavenPomProcessor.processDependencies(bundleInfo.getPath()).stream()
                .filter(dependency -> {
                    Path module = MavenLocalArtifactRegistry.INSTANCE.getProvidedDependencyPath(dependency);
                    return module == null || resolvedBundles.stream()
                        .noneMatch(bundle -> bundle.getFirst().equals(module.getFileName().toString()));
                })
                .toList();
            appendMavenDependencyEntries(dependencies, builder);
        } else if (bundleInfo.getPath().resolve(TEST_FOLDER).toFile().exists()) {
            useFallbackTestLibraries = !appendMavenTestDependencies(bundleInfo.getPath(), builder);
        }
        for (String requireFragment : bundleInfo.getRequireFragments()) {
            builder.append("  <orderEntry type = \"module\" module-name=\"").append(requireFragment)
                .append("\"/>").append("\n");
        }
        if (!bundleInfo.getClasspathLibs().isEmpty()) {
            addLibraryEntry(bundleInfo, builder, true, false, null);
            for (String classpathLib : bundleInfo.getClasspathLibs()) {
                appendClasspathLib(builder, bundleInfo, classpathLib, false);
            }
            endLibraryEntry(builder, result, Set.of());
        }
        Pair<String, VersionRange> fragmentHost = bundleInfo.getFragmentHost();
        if (fragmentHost != null) {
            appendFragmentCompileDependencies(bundleInfo, fragmentHost, builder, result, resolvedBundles);
        }
        Set<String> testLibraries = PathsManager.INSTANCE.getTestLibraries();
        if (useFallbackTestLibraries && testLibraries != null) {
            for (String testLibrary : testLibraries) {
                if (resolvedBundles.stream().noneMatch(bundle -> bundle.getFirst().equals(testLibrary))) {
                    addModuleLibrary(new Pair<>(testLibrary, null), builder, result, resolvedBundles, false, MavenDependency.SCOPE_TEST);
                }
            }
        }
        builder.append(" </component>").append("\n");
        builder.append("</module>");
        return builder.toString();
    }

    private void appendBundleDependencies(
        @NotNull BundleInfo bundleInfo,
        @NotNull StringBuilder builder,
        @NotNull Result result,
        @NotNull Set<Pair<String, Version>> resolvedBundles
    ) throws IOException {
        for (Pair<String, VersionRange> requireBundle : bundleInfo.getRequireBundles()) {
            appendBundleInfo(bundleInfo, requireBundle, builder, result, resolvedBundles);
        }
        if (bundleInfo.getFragmentHost() != null) {
            appendBundleInfo(bundleInfo, bundleInfo.getFragmentHost(), builder, result, resolvedBundles);
            Set<BundleInfo> hosts = result.getBundlesByName(bundleInfo.getFragmentHost().getFirst());
            if (hosts != null) {
                BundleInfo host = getLatestBundle(hosts.stream()
                    .filter(it -> VersionRange.isVersionsCompatible(
                        bundleInfo.getFragmentHost().getSecond(), new Version(it.getBundleVersion())
                    ))
                    .toList()).orElseThrow();
                // Fragments share their host's class space, including non-reexported dependencies.
                appendBundleDependencies(host, builder, result, resolvedBundles);
            }
        }
        for (Pair<String, VersionRange> importPackage : bundleInfo.getImportPackages()) {
            if (bundlePackageImports.get(importPackage) != null) {
                if (importPackage.getSecond() != null) {
                    List<Pair<BundleInfo, Version>> bundleInfos = bundlePackageImports.get(importPackage)
                        .stream()
                        .sorted(Comparator.comparing(Pair::getSecond, Comparator.nullsLast(Comparator.naturalOrder())))
                        .toList();
                    boolean alreadyResolved = false;

                    for (Pair<BundleInfo, Version> info : bundlePackageImports.get(importPackage)) {
                        Pair<String, Version> bundleAndVersion = new Pair<>(
                            info.getFirst().getBundleName(),
                            new Version(info.getFirst().getBundleVersion())
                        );
                        if (resolvedBundles.contains(bundleAndVersion)) {
                            alreadyResolved = true;
                        }
                    }
                    if (!alreadyResolved) {
                        BundleInfo info = bundleInfos.getFirst().getFirst();
                        appendBundleInfo(
                            bundleInfo,
                            new Pair<>(info.getBundleName(), importPackage.getSecond()),
                            builder,
                            result,
                            resolvedBundles
                        );
                        Pair<String, Version> bundleAndVersion = new Pair<>(
                            info.getBundleName(),
                            new Version(info.getBundleVersion())
                        );
                        resolvedBundles.add(bundleAndVersion);
                    }
                } else {
                    for (Pair<BundleInfo, Version> info : bundlePackageImports.get(importPackage)) {
                        if (resolvedBundles.contains(info)) {
                            continue;
                        }
                        appendBundleInfo(
                            bundleInfo,
                            new Pair<>(info.getFirst().getBundleName(), importPackage.getSecond()),
                            builder,
                            result,
                            resolvedBundles
                        );
                        Pair<String, Version> bundleAndVersion = new Pair<>(
                            info.getFirst().getBundleName(),
                            new Version(info.getFirst().getBundleVersion())
                        );
                        resolvedBundles.add(bundleAndVersion);
                    }
                }
            }
        }
    }

    private void appendMavenDependencies(@NotNull Path path, @NotNull StringBuilder builder) throws IOException {
        appendMavenDependencyEntries(MavenPomProcessor.processDependencies(path), builder);
    }

    private void appendFragmentCompileDependencies(
        @NotNull BundleInfo fragment,
        @NotNull Pair<String, VersionRange> host,
        @NotNull StringBuilder builder,
        @NotNull Result result,
        @NotNull Set<Pair<String, Version>> resolvedBundles
    ) throws IOException {
        // Tycho includes the Require-Bundle closure when compiling a fragment. Javac needs it
        // to resolve signatures and supertypes from the fragment's direct dependencies.
        Set<BundleInfo> visited = new HashSet<>();
        visited.add(fragment);
        Deque<Pair<String, VersionRange>> pending = new ArrayDeque<>(fragment.getRequireBundles());
        pending.add(host);
        while (!pending.isEmpty()) {
            BundleInfo required = resolveRequiredBundle(pending.removeFirst(), result);
            if (required != null && visited.add(required)) {
                appendResolvedBundle(required, builder, result, resolvedBundles, false, MavenDependency.SCOPE_PROVIDED);
                pending.addAll(required.getRequireBundles());
            }
        }
    }

    // pom test deps win over the p2 testLibraries list: p2 ships its own junit build, and a dependent maven
    // module compiled against the one from ~/.m2 then resolves a different file at runtime.
    // returns false when the pom has nothing to offer, so the p2 list is used instead
    private boolean appendMavenTestDependencies(@NotNull Path path, @NotNull StringBuilder builder) throws IOException {
        if (!Files.exists(path.resolve("pom.xml"))) {
            return false;
        }
        List<MavenDependency> testDependencies = MavenPomProcessor.processDependencies(path).stream()
            .filter(MavenDependency::isTestScope)
            .toList();
        if (testDependencies.isEmpty()) {
            return false;
        }
        appendMavenDependencyEntries(testDependencies, builder);
        return true;
    }

    private void appendMavenDependencyEntries(
        @NotNull List<MavenDependency> dependencies,
        @NotNull StringBuilder builder
    ) throws IOException {
        Set<Path> processedDependencies = new HashSet<>();
        for (MavenDependency dependency : dependencies) {
            Path dependencyPath = MavenLocalArtifactRegistry.INSTANCE.getProvidedDependencyPath(dependency) == null ?
                MavenLocalArtifactRegistry.INSTANCE.getDowloadedDependencyPath(dependency) :
                MavenLocalArtifactRegistry.INSTANCE.getProvidedDependencyPath(dependency);
            if (dependencyPath == null) {
                continue;
            }
            if (processedDependencies.contains(dependencyPath)) {
                continue; // Skip already processed dependencies
            }
            boolean isThirdParty = dependencyPath.toRealPath().startsWith(getMavenRepositoryPath());
            processedDependencies.add(dependencyPath);
            String scopeAttribute = getIdeaScopeAttribute(dependency.scope());
            // Prevent test dependencies from leaking into dependent modules
            String exportedAttribute = dependency.isTestScope() ? "" : " exported=\"\"";
            if (isThirdParty) {
                String libraryName = getMavenLibraryName(dependency);
                createMavenLibraryConfig(libraryName, dependencyPath);
                builder.append("  <orderEntry type=\"library\" name=\"").append(libraryName).append("\" level=\"project\"")
                    .append(scopeAttribute).append(exportedAttribute).append("/>\n");
            } else {
                referencedMavenModules.add(dependencyPath);
                builder.append("  <orderEntry type = \"module\" module-name=\"").append(dependencyPath.getFileName())
                    .append("\"").append(scopeAttribute).append(exportedAttribute).append("/>").append("\n");
            }
        }
    }

    @NotNull
    private static String getMavenLibraryName(@NotNull MavenDependency dependency) {
        return "Maven: " + dependency.getCoordinates();
    }

    // one shared library per artifact instead of an anonymous copy in every module: IDEA resolves the same jar
    // reached through two module-library entries as two different classes and reports ClassOverriddenAtRuntime
    private void createMavenLibraryConfig(@NotNull String libraryName, @NotNull Path dependencyPath) throws IOException {
        if (!generatedLibraries.add(libraryName)) {
            return;
        }
        String config = "<component name=\"libraryTable\">\n"
            + "  <library name=\"" + libraryName + "\">\n"
            + "    <CLASSES>\n"
            + "      <root url=\"" + getMavenDependencyPath(dependencyPath) + "\"/>\n"
            + "    </CLASSES>\n"
            + "    <JAVADOC />\n"
            + "    <SOURCES />\n"
            + "  </library>\n"
            + "</component>";
        createConfigFile(getLibraryConfigPath().resolve(getLibraryFileName(libraryName)), config);
    }

    @NotNull
    private static String getLibraryFileName(@NotNull String libraryName) {
        return libraryName.replaceAll("[^a-zA-Z0-9_]", "_") + ".xml";
    }

    @NotNull
    private static String getIdeaScopeAttribute(@Nullable String mavenScope) {
        if (mavenScope == null) {
            return "";
        }
        return switch (mavenScope) {
            case MavenDependency.SCOPE_TEST -> " scope=\"TEST\"";
            case MavenDependency.SCOPE_RUNTIME -> " scope=\"RUNTIME\"";
            case MavenDependency.SCOPE_PROVIDED -> " scope=\"PROVIDED\"";
            default -> "";
        };
    }

    @NotNull
    private String getMavenDependencyPath(Path dependencyPath) throws IOException {
        return dependencyPath.toRealPath().startsWith(getMavenRepositoryPath()) ? getFormattedRelativeMavenPath(dependencyPath)
            : getFormattedRelativePath(dependencyPath, false, false);
    }

    private void appendResourceSources(Path path, StringBuilder builder) {
        for (String resourceFolder : RESOURCE_FOLDERS) {
            Path testFolder = path.resolve(resourceFolder);
            if (testFolder.toFile().exists()) {
                builder.append("   <sourceFolder url=\"")
                    .append(getFormattedRelativePath(path.resolve(testFolder), false, false))
                    .append("\" type=\"java-resource\"/>").append("\n");
            }
        }
    }

    private void appendTestSources(@NotNull Path bundlePath, StringBuilder builder) {
        Path testFolder = bundlePath.resolve(TEST_FOLDER);
        if (testFolder.toFile().exists()) {
            builder.append("   <sourceFolder url=\"")
                .append(getFormattedRelativePath(bundlePath.resolve(testFolder), false, false))
                .append("\" isTestSource=\"true\"/>").append("\n");
        }
    }

    @Nullable
    private String generateIMLFeatureConfig(@NotNull FeatureInfo featureInfo) {
        if (featureInfo.getFeatureXmlFile() == null) {
            log.warn("Feature doesn't contain any data");
            return null;
        }
        StringBuilder builder = new StringBuilder();
        builder.append("<module type=\"JAVA_MODULE\" version=\"4\">\n");
        builder.append(" <component name=\"NewModuleRootManager\">\n");
        Path featurePath = featureInfo.getFeatureXmlFile().getParent();
        builder.append("  <exclude-output/>").append("\n");

        {
            builder.append("  <content url=\"").append(getFormattedRelativePath(featurePath, false, false)).append("\">")
                .append("\n");
            builder.append("   <excludeFolder url=\"")
                .append(getFormattedRelativePath(featurePath.resolve("target"), false, false))
                .append("\"/>").append("\n");
            builder.append("  </content>").append("\n");
        }
        builder.append(" </component>").append("\n");
        builder.append("</module>");
        return builder.toString();
    }

    private Properties readBuildConfiguration(Path bundlePath) throws IOException {
        Path resolve = bundlePath.resolve("build.properties");
        return FileUtils.readPropertiesFile(resolve);
    }

    private void appendBundleInfo(
        @NotNull BundleInfo bundleInfo,
        @NotNull Pair<String, VersionRange> requireBundle,
        @NotNull StringBuilder builder,
        @NotNull Result result,
        @NotNull Set<Pair<String, Version>> resolvedBundles
    ) throws IOException {
        BundleInfo bundle = resolveRequiredBundle(requireBundle, result);
        if (bundle != null) {
            boolean exported = bundleInfo.getReexportedBundles().contains(requireBundle.getFirst());
            appendResolvedBundle(bundle, builder, result, resolvedBundles, exported, null);
        }
    }

    @Nullable
    private static BundleInfo resolveRequiredBundle(@NotNull Pair<String, VersionRange> requireBundle, @NotNull Result result) {
        Set<BundleInfo> bundleByName = result.getBundlesByName(requireBundle.getFirst());
        if (bundleByName == null) {
            return null;
        }
        return getLatestBundle(bundleByName.stream()
            .filter(it -> VersionRange.isVersionsCompatible(
                requireBundle.getSecond(),
                new Version(it.getBundleVersion())
            ))
            .toList()
        ).orElseThrow();
    }

    private void appendResolvedBundle(
        @NotNull BundleInfo bundle,
        @NotNull StringBuilder builder,
        @NotNull Result result,
        @NotNull Set<Pair<String, Version>> resolvedBundles,
        boolean exported,
        @Nullable String scope
    ) throws IOException {
        String bundleName = bundle.getBundleName();
        Pair<String, Version> bundleKey = new Pair<>(bundleName, new Version(bundle.getBundleVersion()));
        if (resolvedBundles.contains(bundleKey)) {
            return;
        }
        if (DevPropertiesProducer.isBundleAcceptable(bundleName)) {
            resolvedBundles.add(bundleKey);
            builder.append("  <orderEntry type = \"module\" module-name=\"").append(bundleName).append("\"")
                .append(getIdeaScopeAttribute(scope)).append(exported ? " exported=\"\"" : "").append("/>\n");
        } else {
            addModuleLibrary(bundleKey, builder, result, resolvedBundles, exported, scope);
            resolvedBundles.add(bundleKey);
        }
    }

    // several versions of the same bundle may sit in the dependencies folder, so picking any of them
    // makes the generated workspace differ between runs (e.g. junit-platform-commons 1.x next to jupiter 6.x)
    @NotNull
    private static Optional<BundleInfo> getLatestBundle(@NotNull Collection<BundleInfo> bundles) {
        return bundles.stream().max(Comparator.comparing(it -> new Version(it.getBundleVersion())));
    }

    private void addModuleLibrary(
        @NotNull Pair<String, Version> requiredLibrary,
        @NotNull StringBuilder builder,
        @NotNull Result result,
        @NotNull Set<Pair<String, Version>> resolvedBundles,
        boolean isExported,
        @Nullable String scope
    ) throws IOException {
        Set<BundleInfo> bundles = result.getBundlesByName(requiredLibrary.getFirst());
        if (bundles == null) {
            log.warn("Missing reexported bundle " + requiredLibrary);
            return;
        }
        BundleInfo bundleByName;
        if (requiredLibrary.getSecond() != null) {
            bundleByName = bundles.stream()
                .filter(it -> new Version(it.getBundleVersion()).compareTo(requiredLibrary.getSecond()) == 0)
                .findFirst()
                .orElseThrow();
        } else {
            bundleByName = getLatestBundle(bundles).orElseThrow();
        }
        if (bundleByName.getPath() == null) {
            log.warn("Missing reexported bundle " + requiredLibrary);
            return;
        }
        boolean directoryBundle = bundleByName.getPath().toFile().isDirectory();
        addLibraryEntry(bundleByName, builder, isExported, directoryBundle, scope);
        if (!directoryBundle) {
            Set<Pair<String, Version>> oldResolvedBundles = new LinkedHashSet<>(resolvedBundles);
            appendLibraryInfo(builder, bundleByName, result, resolvedBundles, false);
            HashSet<Pair<String, Version>> diff = new HashSet<>(resolvedBundles);
            diff.removeAll(oldResolvedBundles);
            endLibraryEntry(builder, result, diff);
        } else {
            if (!generatedLibraries.contains(bundleByName.getBundleName())) {
                String libraryConfig = generateXMLLibraryConfig(bundleByName, result);
                if (libraryConfig != null) {
                    createConfigFile(getLibraryConfigPath().resolve(bundleByName.getBundleName() + ".xml"), libraryConfig);
                }
                generatedLibraries.add(bundleByName.getBundleName());
            }
        }
    }

    @Nullable
    private String generateXMLLibraryConfig(@NotNull BundleInfo bundleInfo, Result result) {
        if (bundleInfo.getPath() == null) {
            log.error("Bundle " + bundleInfo.getBundleName() + " path not found");
            return null;
        }
        StringBuilder builder = new StringBuilder();
        builder.append("<component name=\"libraryTable\">").append("\n");
        builder.append(" <library name=\"").append(bundleInfo.getBundleName()).append("\">\n");
        builder.append("   <CLASSES>").append("\n");
        LinkedHashSet<Pair<String, Version>> libraryObjects = new LinkedHashSet<>();
        appendLibraryInfo(builder, bundleInfo, result, libraryObjects, true);
        builder.append("  </CLASSES>").append("\n");
        builder.append("   <SOURCES>").append("\n");
        for (Pair<String, Version> libraryObject : libraryObjects) {
            Set<BundleInfo> sources = result.getBundlesByName(libraryObject.getFirst() + ".source");
            if (sources != null) {
                appendLibraryInfo(
                    builder,
                    sources.stream().filter(it -> it.getBundleVersion()
                        .equals(bundleInfo.getBundleVersion())).findFirst().orElseThrow(),
                    result,
                    libraryObjects,
                    true
                );
            }
        }
        builder.append("   </SOURCES>").append("\n");
        builder.append("   <jarDirectory url=\"")
            .append(getFormattedRelativePath(bundleInfo.getPath().resolve("lib"), true, true))
            .append("\" ").append("recursive=\"false\"/>\n");
        builder.append(" </library>\n");
        builder.append("</component>");
        return builder.toString();
    }

    private void endLibraryEntry(
        @NotNull StringBuilder builder,
        Result result,
        Set<Pair<String, Version>> resolvedBundles
    ) {
        builder.append("     </CLASSES>\n");
        builder.append("     <JAVADOC />\n");
        builder.append("     <SOURCES>\n");
        for (Pair<String, Version> resolvedBundle : resolvedBundles) {
            Collection<RemoteP2BundleInfo> sources = P2RepositoryManager.INSTANCE.getLookupCache()
                .getRemoteBundlesByName(resolvedBundle.getFirst() + ".source");
            Optional<RemoteP2BundleInfo> source = sources.stream()
                .filter(it -> new Version(it.getBundleVersion()).compareTo(resolvedBundle.getSecond()) == 0)
                .findFirst();
            if (source.isPresent()) {
                source.get().resolveBundle();
                appendLibraryInfo(builder, source.get(), result, new LinkedHashSet<>(), false);
            }
        }
        builder.append("     </SOURCES>\n");
        builder.append("   </library>\n");
        builder.append("  </orderEntry>\n");
    }

    private static void addLibraryEntry(@NotNull BundleInfo bundleByName,
                                        @NotNull StringBuilder builder,
                                        boolean isExported,
                                        boolean directoryBundle,
                                        @Nullable String mavenScope) {
        String scope = getIdeaScopeAttribute(mavenScope);
        if (!directoryBundle) {
            builder.append("  <orderEntry type = \"module-library\"").append(scope)
                .append(isExported ? " exported=\"\">" : ">").append("\n");
            builder.append("   <library>\n");
            builder.append("     <CLASSES>\n");
        } else {
            builder.append("  <orderEntry type = \"library\" level=\"project\" name=\"")
                .append(bundleByName.getBundleName()).append("\"").append(scope)
                .append(isExported ? " exported=\"\"/>" : "/>")
                .append("\n");
        }
    }

    private Path getImlModulePath(@NotNull BundleInfo bundleInfo) {
        return PathsManager.INSTANCE.getImlModulesPath().resolve(bundleInfo.getBundleName() + ".iml");
    }

    private Path getImlModulePath(@NotNull FeatureInfo featureInfo) {
        return PathsManager.INSTANCE.getImlModulesPath().resolve(featureInfo.getFeatureName() + ".iml");
    }

    private Path getImplModuleConfigPath() {
        return getIdeaConfigsPath().resolve("modules.xml");
    }

    private Path getIdeaConfigsPath() {
        return PathsManager.INSTANCE.getImlModulesPath().resolve(".idea/");
    }

    private Path getLibraryConfigPath() {
        return getIdeaConfigsPath().resolve("libraries/");
    }

    private Path getMavenRepositoryPath() {
        return PathsManager.INSTANCE.getMavenRepoPath();
    }

    private Path getXMLRunConfigurationPath() {
        return PathsManager.INSTANCE.getImlModulesPath().resolve(".idea/runConfigurations/");
    }

    IMLConfigurationProducer() {
    }
}
