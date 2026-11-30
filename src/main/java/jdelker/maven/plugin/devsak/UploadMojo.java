/*
 * Copyright 2023 jdelker.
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
 *
 * Credits for this code goes to:
 *  - https://github.com/lopht/upload-maven-plugin/
 *  - https://github.com/sonatype/maven-upload-plugin
 */
package jdelker.maven.plugin.devsak;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.AuthCache;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpEntityEnclosingRequestBase;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.FileEntity;
import org.apache.http.impl.auth.BasicScheme;
import org.apache.http.impl.client.BasicAuthCache;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.client.ProxyAuthenticationStrategy;
import org.apache.http.util.EntityUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.shared.model.fileset.FileSet;
import org.apache.maven.shared.model.fileset.util.FileSetManager;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.repository.AuthenticationContext;
import org.eclipse.aether.repository.Proxy;
import org.eclipse.aether.repository.RemoteRepository;

/**
 * Uploads file to remote repository.
 *
 */
@Mojo(name = "upload", requiresProject = false, defaultPhase = LifecyclePhase.DEPLOY)
public class UploadMojo
        extends AbstractMojo {

  /**
   * The path to the file to be uploaded.
   *
   */
  @Parameter(property = "upload.file")
  private File file;

  /**
   * Alternate parameter to specify a set of files to upload.
   *
   */
  @Parameter
  private FileSet fileSet;

  /**
   * The serverId in settings.xml with credentials to use.
   *
   */
  @Parameter(property = "upload.serverId")
  protected String serverId;

  /**
   * The base URL of the server, ie <a href="http://server.example.com/">...</a>.
   *
   */
  @Parameter(property = "upload.serverUrl")
  protected String serverUrl;

  /**
   * The server path where the file will be uploaded, ie path/to/file.ext. Will
   * be appended to the <i>serverUrl</i> parameter.
   *
   */
  @Parameter(property = "upload.serverPath", defaultValue="/")
  private String serverPath;

  /**
   * If true, do not fail build when file is missing.
   *
   */
  @Parameter(property = "upload.ignoreMissing", defaultValue = "false")
  private boolean ignoreMissingFile;

  @Parameter(defaultValue = "${session}", readonly = true, required = true)
  protected MavenSession session;

  /**
   * Set to true to skip execution.
   *
   */
  @Parameter(property = "upload.skip", defaultValue = "false")
  protected boolean skip;

  /**
   * Set to true if the server requires credentials in the initial request.
   *
   */
  @Parameter(property = "upload.preemptiveAuth", defaultValue = "false")
  protected boolean preemptiveAuth;

  /**
   * Custom HTTP headers to add to each request.
   *
   */
  @Parameter
  protected Map<String, String> headers;

  /**
   * Use POST instead of PUT
   *
   */
  @Parameter(property = "upload.post", defaultValue = "false")
  protected boolean usePOST;


  @Override
  public void execute() throws MojoExecutionException {

    if (skip) {
      getLog().info("Skipping execution per configuration");
      return;
    }

    List<File> filesToUpload = getFiles();

    RemoteRepository repository = getRemoteRepository();

    CloseableHttpClient client = getHttpClient(repository);

    String url = getTargetUrl(repository);

    for (File f : filesToUpload) {
      if (ignoreMissingFile && !f.exists()) {
        getLog().info("File does not exist, ignoring " + f.getAbsolutePath());
        continue;
      }
      uploadFile(client, f, url);
    }
  }

  protected RemoteRepository getRemoteRepository() {
    Objects.requireNonNull(serverId, "serverId must not be null");
    Objects.requireNonNull(serverUrl, "serverUrl must not be null");

    RepositorySystemSession repoSession = session.getRepositorySession();

    RemoteRepository repository = new RemoteRepository.Builder(serverId, "default", serverUrl).build();

    // Resolve proxy and credentials via the session's selectors (settings.xml)
    // Note: mirrors are intentionally not applied, same as before.
    RemoteRepository.Builder builder = new RemoteRepository.Builder(repository);
    if (repoSession.getProxySelector() != null) {
      builder.setProxy(repoSession.getProxySelector().getProxy(repository));
    }
    if (repoSession.getAuthenticationSelector() != null) {
      builder.setAuthentication(repoSession.getAuthenticationSelector().getAuthentication(repository));
    }
    return builder.build();
  }

  protected CloseableHttpClient getHttpClient(RemoteRepository repository)
          throws MojoExecutionException {
    HttpClientBuilder clientBuilder = HttpClients.custom();
    CredentialsProvider credsProvider = null;
    RepositorySystemSession repoSession = session.getRepositorySession();

    // forRepository() returns null if the repository has no authentication
    try (AuthenticationContext authCtx = AuthenticationContext.forRepository(repoSession, repository)) {
      if (authCtx != null) {
        String username = authCtx.get(AuthenticationContext.USERNAME);
        String password = authCtx.get(AuthenticationContext.PASSWORD);
        getLog().debug("Found credentials: username=" + username);
        credsProvider = new BasicCredentialsProvider();
        credsProvider.setCredentials(
                new AuthScope(AuthScope.ANY),
                new UsernamePasswordCredentials(username, password));
        clientBuilder.setDefaultCredentialsProvider(credsProvider);
      }
    }

    Proxy proxy = repository.getProxy();
    if (proxy != null) {
      String type = proxy.getType();
      if (type == null || Proxy.TYPE_HTTP.equalsIgnoreCase(type) || Proxy.TYPE_HTTPS.equalsIgnoreCase(type)) {
        getLog().debug("Found Proxy configuration: " + proxy.getHost() + ":" + proxy.getPort());
        HttpHost proxyHost = new HttpHost(proxy.getHost(), proxy.getPort());
        clientBuilder.setProxy(proxyHost);

        try (AuthenticationContext proxyCtx = AuthenticationContext.forProxy(repoSession, repository)) {
          if (proxyCtx != null) {
            String proxyUser = proxyCtx.get(AuthenticationContext.USERNAME);
            String proxyPassword = proxyCtx.get(AuthenticationContext.PASSWORD);
            getLog().debug("Found proxy credentials: username=" + proxyUser);
            if (credsProvider == null) {
              credsProvider = new BasicCredentialsProvider();
              clientBuilder.setDefaultCredentialsProvider(credsProvider);
            }
            credsProvider.setCredentials(
                    new AuthScope(proxyHost),
                    new UsernamePasswordCredentials(proxyUser, proxyPassword));
            clientBuilder.setProxyAuthenticationStrategy(new ProxyAuthenticationStrategy());
          }
        }
      } else {
        throw new MojoExecutionException("Proxy protocol " + type + " is not supported yet");
      }
    }
    return clientBuilder.build();
  }

  protected void uploadFile(CloseableHttpClient client, File file, String targetUrl)
          throws MojoExecutionException {
    getLog().info("Uploading " + file.getAbsolutePath() + " to " + targetUrl);
    HttpEntityEnclosingRequestBase request;
    if (usePOST) {
      request = new HttpPost(targetUrl);
    } else {
      request = new HttpPut(targetUrl);
    }
    CloseableHttpResponse response;
    try {
      // Set Content type
      ContentType contentType = null;
      if (file.getName().endsWith(".xml")) {
        contentType = ContentType.APPLICATION_XML;
      }

      // Add the file to the PUT request
      request.setEntity(new FileEntity(file, contentType));

      if (null != headers) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
          request.addHeader(entry.getKey(), entry.getValue());
        }
      }

      if (preemptiveAuth) {
        // Auth target host
        URL aURL = new URI(targetUrl).toURL();
        HttpHost target = new HttpHost(aURL.getHost(), aURL.getPort(), aURL.getProtocol());
        // Create AuthCache instance
        AuthCache authCache = new BasicAuthCache();
        // Generate BASIC scheme object and add it to the local auth cache
        BasicScheme basicAuth = new BasicScheme();
        authCache.put(target, basicAuth);
        // Add AuthCache to the execution context
        HttpClientContext localContext = HttpClientContext.create();
        localContext.setAuthCache(authCache);
        // Execute request with pre-emptive authentication
        response = client.execute(request, localContext);
      } else {
        // Execute request, server will prompt for authentication if needed
        response = client.execute(request);
      }

      int status = response.getStatusLine().getStatusCode();
      if (status < 200 || status > 299) {
        String message = "Could not upload file: " + response.getStatusLine().toString();
        getLog().error(message);
        String responseBody = EntityUtils.toString(response.getEntity());
        if (responseBody != null) {
          getLog().info(responseBody);
        }
        throw new MojoExecutionException(message);
      }
    } catch (IOException e) {
      throw new MojoExecutionException("Could not upload file: ", e);
    } catch (URISyntaxException e) {
      throw new MojoExecutionException("Invalid URL: " + targetUrl, e);
    } finally {
      request.releaseConnection();
    }
  }

  protected String getTargetUrl(RemoteRepository repository) {
    StringBuilder sb = new StringBuilder(repository.getUrl());

    if (!repository.getUrl().endsWith("/") && !serverPath.startsWith("/")) {
      sb.append("/");
    }

    sb.append(serverPath);

    return sb.toString();
  }

  protected List<File> getFiles() {

    List<File> fileList = new ArrayList<>();

    if (file != null) {
      fileList.add(file);
    }

    if (fileSet != null) {
      FileSetManager fileSetManager = new FileSetManager(getLog(), true);
      String[] files = fileSetManager.getIncludedFiles(fileSet);

      if (files == null || files.length == 0) {
        getLog().info("No files found from fileSet.");
      } else {
        for (String fileName : files) {
          File f = new File(fileSet.getDirectory(), fileName);
          fileList.add(f);
        }
      }
    }
    return fileList;
  }

}
