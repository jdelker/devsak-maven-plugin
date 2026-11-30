/*
 * CopyWithDependencies
 *
 * Copyright (c) 2022-2023 Joerg Delker
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package jdelker.maven.plugin.devsak;

import jdelker.maven.plugin.devsak.util.DependencyUtil;
import org.apache.commons.lang3.StringUtils;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.ProjectBuildingRequest;
import org.codehaus.plexus.util.FileUtils;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactType;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyFilter;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.filter.AndDependencyFilter;
import org.eclipse.aether.util.filter.PatternExclusionsDependencyFilter;
import org.eclipse.aether.util.filter.PatternInclusionsDependencyFilter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Goal that copies an artifact, including its dependencies from the repository
 * to a defined location.
 *
 * @author delker
 * @since 1.0
 */
@Mojo(name = "copy-with-dependencies", defaultPhase = LifecyclePhase.PREPARE_PACKAGE, threadSafe = true)
public class CopyWithDependenciesMojo extends AbstractMojo {

  public static final String TRACKING_FILENAME = "copy-with-dependencies.tracking";
  private final Set<String> copiedArtifacts = new HashSet<>();
  /**
   * The Maven session
   */
  @Parameter(defaultValue = "${session}", readonly = true, required = true)
  protected MavenSession session;
  /**
   * Collection of ArtifactItems to work on.
   * <p>
   * See <a href="./usage.html">Usage</a> for details.
   */
  @Parameter
  private List<ArtifactItem> artifactItems;
  /**
   * Track installed artifacts, so they are not copied on any subsequent build.
   */
  @Parameter(defaultValue = "true")
  private boolean artifactTracking;
  /**
   * Directory to store marker filesF
   */
  @Parameter(defaultValue = "${project.build.directory}/copied-artifacts", required = true)
  private File outputDirectory;
  /**
   * Directory to store marker files
   */
  @Parameter(defaultValue = "${project.build.directory}/.markers", required = true)
  private File markersDirectory;
  @Component
  private RepositorySystem repoSystem;
  @Parameter(defaultValue = "${repositorySystemSession}", readonly = true, required = true)
  private RepositorySystemSession repoSession;
  @Parameter(defaultValue = "${project.remoteProjectRepositories}", readonly = true, required = true)
  private List<RemoteRepository> remoteRepos;

  private static List<String> splitPatterns(String patterns) {
    List<String> result = new ArrayList<>();
    for (String p : patterns.split(",")) {
      String trimmed = p.trim();
      if (!trimmed.isEmpty()) {
        result.add(trimmed);
      }
    }
    return result;
  }

  /**
   * Main entry into mojo.This method gets the ArtifactItems and iterates
   * through each one passing it to copyArtifact.
   *
   * @throws MojoExecutionException                       with a message if an error occurs.
   * @throws org.apache.maven.plugin.MojoFailureException when no artifactItems
   *                                                      are present
   * @see ArtifactItem
   */
  @Override
  public void execute()
      throws MojoExecutionException, MojoFailureException {

    if (artifactItems == null || artifactItems.isEmpty()) {
      throw new MojoFailureException("Either artifact or artifactItems is required ");
    }

    readTrackingFile();
    for (ArtifactItem artifactItem : artifactItems) {
      String itemId = artifactItem.toString();
      if (!artifactTracking || !copiedArtifacts.contains(itemId)) {
        getLog().info("Processing " + itemId);
        copyArtifactWithDependencies(artifactItem);
      } else {
        getLog().info("Skipping already processed " + itemId);
      }
      copiedArtifacts.add(itemId);
    }
    writeTrackingFile();
  }

  /**
   * Resolves the artifact and all its dependencies from the repository and
   * copies it to the specified location.
   *
   * @param artifactItem containing the information about the Artifact
   *
   * @throws MojoExecutionException with a message if an error occurs.
   */
  protected void copyArtifactWithDependencies(ArtifactItem artifactItem)
      throws MojoExecutionException {

    // determine output directory
    File outputDir = artifactItem.getOutputDirectory();
    if (outputDir == null) {
      outputDir = outputDirectory;
    }

    // handle filters
    DependencyFilter filter = getFilter(artifactItem);

    try {
      // "type" (jar, test-jar, ejb...) must be mapped to extension/classifier
      String type = artifactItem.getType();
      ArtifactType artifactType = repoSession.getArtifactTypeRegistry().get(type);
      String extension = artifactType != null ? artifactType.getExtension() : type;
      String classifier = artifactItem.getClassifier() != null
          ? artifactItem.getClassifier()
          : (artifactType != null ? artifactType.getClassifier() : "");

      Artifact root = new DefaultArtifact(
          artifactItem.getGroupId(), artifactItem.getArtifactId(),
          classifier, extension, artifactItem.getVersion()
      );

      CollectRequest collectRequest =
          new CollectRequest(new Dependency(root, JavaScopes.COMPILE), remoteRepos);
      DependencyRequest request = new DependencyRequest(collectRequest, filter);

      DependencyResult result = repoSystem.resolveDependencies(repoSession, request);

      for (ArtifactResult ar : result.getArtifactResults()) {
        Artifact a = ar.getArtifact();
        File destFile = new File(outputDir, DependencyUtil.getFormattedFileName(a, false));
        copyFile(a.getFile(), destFile);
      }
    } catch (DependencyResolutionException ex) {
      throw new MojoExecutionException("failed to copy dependencies", ex);
    }
  }

  /**
   * Does the actual copy of the file and logging.
   *
   * @param artifact represents the file to copy.
   * @param destFile file name of destination file.
   *
   * @throws MojoExecutionException with a message if an error occurs.
   */
  protected void copyFile(File artifact, File destFile)
      throws MojoExecutionException {
    try {
      getLog().info("Copying " + artifact.getName() + " to " + destFile);
      FileUtils.copyFile(artifact, destFile);
    } catch (IOException e) {
      throw new MojoExecutionException("Error copying artifact from " + artifact + " to " + destFile, e);
    }
  }

  /**
   * Generate a new ProjectBuildingRequest populated from the current session
   * and the current project remote repositories, used to resolve artifacts.
   *
   * @return ProjectBuildingRequest
   */
  public ProjectBuildingRequest getProjectBuildingRequest() {
    return new DefaultProjectBuildingRequest(session.getProjectBuildingRequest());
  }

  private void readTrackingFile() throws MojoFailureException {
    File trackingFile = new File(markersDirectory, TRACKING_FILENAME);
    try {
      if (artifactTracking && trackingFile.exists()) {
        copiedArtifacts.addAll(Files.readAllLines(trackingFile.toPath()));
      }
    } catch (IOException ex) {
      throw new MojoFailureException("unable to read tracking file: " + trackingFile, ex);
    }
  }

  private void writeTrackingFile() throws MojoFailureException {
    File trackingFile = new File(markersDirectory, TRACKING_FILENAME);
    try {
      if (artifactTracking && !copiedArtifacts.isEmpty()) {
        if (!markersDirectory.exists()) {
          markersDirectory.mkdirs();
        }
        Files.write(trackingFile.toPath(), copiedArtifacts, StandardOpenOption.CREATE);
      }
    } catch (IOException ex) {
      throw new MojoFailureException("unable to write tracking file: " + trackingFile, ex);
    }
  }

  private DependencyFilter getFilter(ArtifactItem artifactItem) {
    List<DependencyFilter> filterList = new ArrayList<>();

    String excludes = artifactItem.getExcludes();
    if (StringUtils.isNotEmpty(excludes)) {
      filterList.add(new PatternExclusionsDependencyFilter(splitPatterns(excludes)));
    }
    String includes = artifactItem.getIncludes();
    if (StringUtils.isNotEmpty(includes)) {
      filterList.add(new PatternInclusionsDependencyFilter(splitPatterns(includes)));
    }

    return filterList.isEmpty() ? null : new AndDependencyFilter(filterList);
  }

  /**
   * POJO for an artifact item.
   *
   * @author jdelker
   */
  public static class ArtifactItem {

    /**
     * Group Id of Artifact
     *
     * @parameter
     * @required
     */
    private String groupId;

    /**
     * Name of Artifact
     *
     * @parameter
     * @required
     */
    private String artifactId;

    /**
     * Version of Artifact
     *
     * @parameter
     */
    private String version = null;

    /**
     * Type of Artifact (WAR, JAR, etc.)
     *
     * @parameter
     * @required
     */
    private String type = "jar";

    /**
     * Classifier for Artifact (tests,sources,etc)
     *
     * @parameter
     */
    private String classifier;

    /**
     * Location to use for this Artifact. Overrides default location.
     *
     * @parameter
     */
    private File outputDirectory;

    /**
     * Provides ability to change destination file name
     *
     * @parameter
     */
    private String destFileName;

    /**
     * A comma separated list of artifacts patterns to include.
     */
    private String includes;

    /**
     * A comma separated list of artifacts patterns to exclude.
     */
    private String excludes;

    /**
     * Default constructor.
     */
    public ArtifactItem() {
      // default constructor
    }

    private String filterEmptyString(String in) {
      if ("".equals(in)) {
        return null;
      }
      return in;
    }

    /**
     * @return Returns the artifactId.
     */
    public String getArtifactId() {
      return artifactId;
    }

    /**
     * @param theArtifact The artifactId to set.
     */
    public void setArtifactId(String theArtifact) {
      this.artifactId = filterEmptyString(theArtifact);
    }

    /**
     * @return Returns the groupId.
     */
    public String getGroupId() {
      return groupId;
    }

    /**
     * @param groupId The groupId to set.
     */
    public void setGroupId(String groupId) {
      this.groupId = filterEmptyString(groupId);
    }

    /**
     * @return Returns the type.
     */
    public String getType() {
      return type;
    }

    /**
     * @param type The type to set.
     */
    public void setType(String type) {
      this.type = filterEmptyString(type);
    }

    /**
     * @return Returns the version.
     */
    public String getVersion() {
      return version;
    }

    /**
     * @param version The version to set.
     */
    public void setVersion(String version) {
      this.version = filterEmptyString(version);
    }

    /**
     * @return Returns the base version.
     */
    public String getBaseVersion() {
      return ArtifactUtils.toSnapshotVersion(version);
    }

    /**
     * @return Classifier.
     */
    public String getClassifier() {
      return classifier;
    }

    /**
     * @param classifier Classifier.
     */
    public void setClassifier(String classifier) {
      this.classifier = filterEmptyString(classifier);
    }

    @Override
    public String toString() {
      if (this.classifier == null) {
        return groupId + ":" + artifactId + ":" + Objects.toString(version, "?") + ":" + type;
      } else {
        return groupId + ":" + artifactId + ":" + classifier + ":" + Objects.toString(version, "?") + ":"
            + type;
      }
    }

    /**
     * @return Returns the location.
     */
    public File getOutputDirectory() {
      return outputDirectory;
    }

    /**
     * @param outputDirectory The outputDirectory to set.
     */
    public void setOutputDirectory(File outputDirectory) {
      this.outputDirectory = outputDirectory;
    }

    /**
     * @return Returns the location.
     */
    public String getDestFileName() {
      return destFileName;
    }

    /**
     * @param destFileName The destFileName to set.
     */
    public void setDestFileName(String destFileName) {
      this.destFileName = filterEmptyString(destFileName);
    }

    /**
     * @return Returns a comma separated list of excluded items
     */
    public String getExcludes() {
      return DependencyUtil.cleanToBeTokenizedString(this.excludes);
    }

    /**
     * @param excludes A comma separated list of items to exclude i.e.
     *                 <code>**\/*.xml, **\/*.properties</code>
     */
    public void setExcludes(String excludes) {
      this.excludes = excludes;
    }

    /**
     * @return Returns a comma separated list of included items
     */
    public String getIncludes() {
      return DependencyUtil.cleanToBeTokenizedString(this.includes);
    }

    /**
     * @param includes A comma separated list of items to include i.e.
     *                 <code>**\/*.xml, **\/*.properties</code>
     */
    public void setIncludes(String includes) {
      this.includes = includes;
    }
  }

}
