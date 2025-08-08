package com.example.codeanalyzer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.kohsuke.github.GHPullRequest;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.GitHubBuilder;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class PRQualityAnalyzer {

    private static final String PROJECT_ID = "agentic-ai-poc-467214"; // <--- REPLACE WITH YOUR GCP PROJECT ID
    private static final String LOCATION = "us-central1"; // Or your preferred region
    private static final String MODEL_NAME = "gemini-2.5-pro"; // Or gemini-1.5-flash for faster, cheaper inference
    private static final String CLONE_BASE_DIR = "cloned_repos_pr"; // Directory to clone repos into
    private static final String RESULTS_DIR = "pr_analysis_results"; // Directory to save analysis results
    private static final int NUM_RECENT_PRS_TO_ANALYZE = 1; // Number of most recent PRs to analyze per repo

    // Configure your GitHub (or other Git host) repositories
    // Use full repository name "owner/repo-name"
    private static final List<String> GITHUB_REPO_NAMES = Arrays.asList(
            //"checkstyle/checkstyle",
            "viniltech66/leetcode" // Another example, might be too large for full diffs on all PRs
            // Add more "owner/repo-name" as needed
    );

    // IMPORTANT: For private repos or higher rate limits, you need a GitHub Personal Access Token (PAT).
    // Store this securely, e.g., in an environment variable, not hardcoded.
    private static final String GITHUB_TOKEN = System.getenv("GITHUB_TOKEN"); // Set this environment variable

    public static void main(String[] args) {
        if (GITHUB_TOKEN == null || GITHUB_TOKEN.isEmpty()) {
            System.err.println("Error: GITHUB_TOKEN environment variable is not set. Cannot authenticate with GitHub API.");
            System.err.println("Please set it (e.g., export GITHUB_TOKEN=YOUR_PAT) or adjust the code for public access only.");
            return;
        }

        // Ensure results directory exists
        new File(RESULTS_DIR).mkdirs();

        ExecutorService executor = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
        Map<String, Repository> clonedRepos = new ConcurrentHashMap<>(); // To store cloned repos for reuse

        try {
            // Initialize GitHub client
            GitHub github = new GitHubBuilder().withOAuthToken(GITHUB_TOKEN).build();
            //github.checkRateLimit(); // Check initial rate limit

            // Initialize the Vertex AI Gemini client once
            Client geminiClient = Client.builder()
                    .project(PROJECT_ID)
                    .location(LOCATION)
                    .vertexAI(true)
                    .build();

            for (String repoName : GITHUB_REPO_NAMES) {
               //executor.submit(() -> {
                    GHRepository ghRepo = null;
                    Git jgitRepo = null; // JGit object for this repository
                    try {
                        System.out.println("Fetching repository: " + repoName);
                        ghRepo = github.getRepository(repoName);

                        // Clone the repository once for JGit operations
                        File localPath = new File(CLONE_BASE_DIR, ghRepo.getName());
                        if (localPath.exists()) {
                            FileUtils.deleteDirectory(localPath);
                        }
                        System.out.println("Cloning " + ghRepo.getHtmlUrl() + " into " + localPath.getAbsolutePath());
                        jgitRepo = Git.cloneRepository()
                                .setURI(ghRepo.getHtmlUrl().toString()) // Use HTTPS URL for cloning
                                .setDirectory(localPath)
                                .setCredentialsProvider(new UsernamePasswordCredentialsProvider(GITHUB_TOKEN, "")) // PAT as password
                                .call();
                        clonedRepos.put(repoName, jgitRepo.getRepository()); // Store JGit Repository for later use
                        System.out.println("Cloning complete for " + repoName);


                        // Fetch recent Pull Requests
                        // State.ALL includes open, closed, merged. Ordering by updated date (desc) implicitly
                        // Fetch the last 5 pull requests (OPEN state only; can be MERGED or CLOSED too)
                        List<GHPullRequest> pullRequests = null; // Limit to 5
                        try {
                            pullRequests = ghRepo.queryPullRequests()
                                    .state(org.kohsuke.github.GHIssueState.OPEN) // Can also use CLOSED
                                    .list()
                                    .toList()
                                    .subList(0, 1);
                        } catch (IOException e) {
                           System.out.println(e.getMessage());
                        }

                        if (pullRequests.isEmpty()) {
                            System.out.println("No pull requests found for " + repoName);
                            return;
                        }

                        System.out.println("Analyzing " + pullRequests.size() + " recent pull requests for " + repoName);

                        for (GHPullRequest pr : pullRequests) {
                            System.out.println("  Processing PR #" + pr.getNumber() + ": " + pr.getTitle());
                            try {
                                String diffContent = getPRDiffContent(pr, jgitRepo.getRepository());
                                if (diffContent == null || diffContent.trim().isEmpty()) {
                                    System.out.println("    No significant diff content found for PR #" + pr.getNumber());
                                    continue;
                                }

                                // Craft the prompt for the LLM
                                String prompt = "As an expert Java code reviewer with a strong focus on best practices, security, and performance, analyze the following Git diff for a Java Pull Request. " +
                                        "Identify critical mistakes (e.g., potential bugs, security vulnerabilities, performance issues, bad practices like excessive coupling, lack of error handling, or unclear variable names). " +
                                        "Provide concrete suggestions for improvement with specific code examples if applicable. " +
                                        "Also, provide a brief summary of the overall code quality of the changes in this PR. " +
                                        "Focus only on the changes presented in the diff, not the entire codebase. " +
                                        "Format your response clearly with headings for 'Summary of Changes', 'Overall Code Quality Assessment', 'Critical Mistakes Identified', and 'Suggestions for Improvement'.\n\n" +
                                        "Pull Request Title: " + pr.getTitle() + "\n" +
                                        "Pull Request URL: " + pr.getHtmlUrl() + "\n" +
                                        "Git Diff:\n```diff\n" + diffContent + "\n```";

                                // Send the prompt to Gemini
                                // Add a basic retry mechanism for API calls
                                //String analysisResult = callGeminiWithRetry(geminiClient, prompt, MODEL_NAME);
                                String analysisResult = callGeminiWithRetry1(PROJECT_ID, prompt);

                                // Save the analysis result to a file
                                String resultFileName = RESULTS_DIR + "/" + repoName.replace("/", "_") + "_PR_" + pr.getNumber() + ".txt";
                                Files.write(Paths.get(resultFileName), analysisResult.getBytes(StandardCharsets.UTF_8));
                                System.out.println("    Analysis saved to: " + resultFileName);

                            } catch (Exception e) {
                                System.err.println("    Error analyzing PR #" + pr.getNumber() + ": " + e.getMessage());
                            }
                        }

                    } catch (IOException | GitAPIException e) {
                        System.err.println("Error processing repository " + repoName + ": " + e.getMessage());
                    } finally {
                        // Close JGit repo and clean up cloned directory
                        if (jgitRepo != null) {
                            jgitRepo.close();
                        }
                        File localPath = new File(CLONE_BASE_DIR, ghRepo != null ? ghRepo.getName() : getRepoNameFromUrl(repoName));
                        if (localPath.exists()) {
                            try {
                                System.out.println("Cleaning up " + localPath.getAbsolutePath());
                                FileUtils.deleteDirectory(localPath);
                            } catch (IOException e) {
                                System.err.println("Failed to delete directory " + localPath.getAbsolutePath() + ": " + e.getMessage());
                            }
                        }
                    }
                //});
            }

            //executor.shutdown();
            //executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS); // Wait for all tasks to complete

            geminiClient.close(); // Close the Gemini client when all processing is done

            System.out.println("\n--- All selected PRs analyzed. Results saved in " + RESULTS_DIR + " ---");

        } catch (Exception e) {
            System.err.println("Application error: " + e.getMessage());
           // Thread.currentThread().interrupt(); // Restore interrupt status
        }
    }

    // This method gets the diff content of a PR.
    // It first tries to get the patch directly from GitHub API.
    // If not feasible/desired for large diffs, it can use JGit to calculate locally.
    private static String getPRDiffContent(GHPullRequest pr, Repository repository) throws IOException, GitAPIException {
        // Option 1: Get the patch directly from GitHub API (simpler, but API might limit size or rate)
        // This is often good enough for most PRs


        // Option 2: If API patch is empty or too small/limited, use JGit to calculate the diff locally
        // This requires the repository to be cloned and updated
        System.out.println("    GitHub API patch is empty or not available. Calculating diff using JGit...");

        try (RevWalk revWalk = new RevWalk(repository)) {
            RevCommit baseCommit = revWalk.parseCommit(ObjectId.fromString(pr.getBase().getSha()));
            RevCommit headCommit = revWalk.parseCommit(ObjectId.fromString(pr.getHead().getSha()));

            // Ensure we have both commits locally (e.g., fetch from remote if not)
            // For a fresh clone, the base might not be directly available as a parent of head.
            // You might need to fetch `base.ref` and `head.ref` specifically if they are not already in your local clone
            // For simplicity, we assume the clone covered these.
            // If pr.getBase().getRef() and pr.getHead().getRef() point to branches, you'd fetch them:
            // Git.wrap(repository).fetch().setRefSpecs(new RefSpec("refs/heads/" + pr.getBase().getRef() + ":refs/remotes/origin/" + pr.getBase().getRef())).call();
            // Git.wrap(repository).fetch().setRefSpecs(new RefSpec("refs/heads/" + pr.getHead().getRef() + ":refs/remotes/origin/" + pr.getHead().getRef())).call();


            try (
                    ObjectReader reader = repository.newObjectReader();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    DiffFormatter diffFormatter = new DiffFormatter(out)
            ) {
                diffFormatter.setRepository(repository);
                diffFormatter.setDetectRenames(true); // Enable rename detection

                List<DiffEntry> diffs = diffFormatter.scan(baseCommit.getTree(), headCommit.getTree());
                for (DiffEntry entry : diffs) {
                    // Filter for Java files only, or specific file types if desired
                    if (entry.getOldPath().endsWith(".java") || entry.getNewPath().endsWith(".java")) {
                        diffFormatter.format(entry);
                    }
                }
                diffFormatter.flush(); // Ensure all buffered output is written

                String jgitDiff = out.toString(StandardCharsets.UTF_8.name());

                // Basic check for diff size before sending to LLM (optional, but good for context window)
                if (jgitDiff.length() > 500 * 1024) { // e.g., limit to 500KB diff
                    System.out.println("      Warning: JGit diff for PR #" + pr.getNumber() + " is very large (" + jgitDiff.length() + " bytes). Truncating or skipping for POC.");
                    // You might truncate here or decide not to send it.
                    return jgitDiff.substring(0, Math.min(jgitDiff.length(), 500 * 1024)); // Truncate
                }
                return jgitDiff;
            }
        } catch (Exception e) {
            System.err.println("Error generating JGit diff for PR #" + pr.getNumber() + ": " + e.getMessage());
            return null;
        }
    }

    private static String callGeminiWithRetry1(String projectId, String prompt) throws IOException, InterruptedException {
        String url = "https://us-central1-aiplatform.googleapis.com/v1/projects/" + projectId +
                "/locations/us-central1/publishers/google/models/gemini-2.5-pro:generateContent";

        String token = getAccessToken();
        String requestBody = "{ \"contents\": [ { \"role\": \"user\", \"parts\": [ { \"text\": \"" +
                prompt.replace("\"", "\\\"") + "\" } ] } ] }";

        int maxRetries = 3;
        long delay = 1000;
        for (int i = 0; i < maxRetries; i++) {
            HttpURLConnection conn = null;
            try {
                URL apiUrl = new URL(url);
                conn = (HttpURLConnection) apiUrl.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Authorization", "Bearer " + token);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(requestBody.getBytes(StandardCharsets.UTF_8));
                }

                int responseCode = conn.getResponseCode();
                if (responseCode == 200) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String jsonResponse = br.lines().collect(Collectors.joining("\n"));

                        // ✅ Extract the "text" from JSON response
                        ObjectMapper mapper = new ObjectMapper();
                        JsonNode root = mapper.readTree(jsonResponse);
                        JsonNode textNode = root.path("candidates").get(0).path("content").path("parts").get(0).path("text");

                        return formatReadable(textNode.asText());
                    }
                } else {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getErrorStream(), StandardCharsets.UTF_8))) {
                        System.err.println("Attempt " + (i + 1) + " failed. Status: " + responseCode + " Response: " + br.lines().collect(Collectors.joining("\n")));
                    }
                }
            } catch (IOException e) {
                System.err.println("IOException: " + e.getMessage());
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }

            Thread.sleep(delay);
            delay *= 2;
        }

        throw new IOException("Failed to call Gemini API after " + maxRetries + " retries.");
    }
    private static String formatReadable(String text) {
        // Basic cleanup to make output easier to read
        return text.replace("\\n", "\n")
                .replace("###", "\n###")  // Add spacing before sections
                .trim();
    }

    private static String callGeminiWithRetry(Client unusedClient, String prompt, String modelName) throws IOException, InterruptedException {
        int maxRetries = 3;
        long delay = 1000; // 1 second initial delay

        String projectId = PROJECT_ID; // From your class constant
        String location = LOCATION;    // From your class constant

        String endpoint = String.format(
                "https://%s-aiplatform.googleapis.com/v1/projects/%s/locations/%s/publishers/google/models/%s:predict",
                location, projectId, location, modelName
        );

        String token = getAccessToken(); // Uses gcloud auth print-access-token

        // Escape prompt for JSON safety
        String jsonBody = String.format("""
    {
      "instances": [
        {"content": "%s"}
      ],
      "parameters": {
        "temperature": 0.2,
        "maxOutputTokens": 512
      }
    }
    """, prompt.replace("\"", "\\\""));

        HttpClient httpClient = HttpClient.newHttpClient();

        for (int i = 0; i < maxRetries; i++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 200) {
                    return extractTextFromResponse(response.body());
                } else {
                    System.err.println("Attempt " + (i + 1) + " failed. Status: " + response.statusCode() + " Response: " + response.body());
                }

            } catch (IOException e) {
                System.err.println("IOException during Gemini call (attempt " + (i + 1) + "): " + e.getMessage());
            }

            System.out.println("Retrying in " + delay + "ms...");
            Thread.sleep(delay);
            delay *= 2; // Exponential backoff
        }

        throw new IOException("Failed to call Vertex AI after " + maxRetries + " attempts.");
    }

    private static String getAccessToken() throws IOException, InterruptedException {
        Process process = new ProcessBuilder("gcloud", "auth", "print-access-token").start();
        return new String(process.getInputStream().readAllBytes()).trim();
    }

    private static String extractTextFromResponse(String jsonResponse) {
        // Simple parse: look for "content" text
        int idx = jsonResponse.indexOf("\"content\":");
        if (idx != -1) {
            int start = jsonResponse.indexOf("\"", idx + 10) + 1;
            int end = jsonResponse.indexOf("\"", start);
            if (start > 0 && end > start) {
                return jsonResponse.substring(start, end);
            }
        }
        return jsonResponse;
    }

    private static String getRepoNameFromUrl(String repoUrl) {
        int lastSlash = repoUrl.lastIndexOf('/');
        int dotGit = repoUrl.lastIndexOf(".git");
        if (lastSlash != -1) {
            if (dotGit != -1 && dotGit > lastSlash) {
                return repoUrl.substring(lastSlash + 1, dotGit);
            }
            return repoUrl.substring(lastSlash + 1);
        }
        return repoUrl;
    }
}