package com.pocketide.app.ui.repo;

import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.widget.EditText;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import com.pocketide.app.data.api.ApiClient;
import com.pocketide.app.data.model.GitHubModels;
import com.pocketide.app.databinding.ActivityRepoDetailBinding;
import com.pocketide.app.ui.actions.ActionRunDetailActivity;
import com.pocketide.app.ui.editor.EditorActivity;
import com.pocketide.app.ui.issues.IssuesActivity;
import com.pocketide.app.ui.pr.PrListActivity;
import java.io.*;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

public class RepoDetailActivity extends AppCompatActivity {
    private ActivityRepoDetailBinding b;
    private FileTreeAdapter adapter;
    private String owner, repo, branch, currentPath = "";

    private final ActivityResultLauncher<String[]> filePicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) uploadSingleFile(uri);
            });

    private final ActivityResultLauncher<String[]> zipPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) importZipToRepo(uri);
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        b = ActivityRepoDetailBinding.inflate(getLayoutInflater());
        setContentView(b.getRoot());

        owner = getIntent().getStringExtra("owner");
        repo = getIntent().getStringExtra("repo");
        branch = getIntent().getStringExtra("branch");
        if (branch == null) branch = "main";

        b.tvRepoTitle.setText(repo);
        b.tvBranchChip.setText(branch + " ▾");
        b.btnBack.setOnClickListener(v -> finish());

        adapter = new FileTreeAdapter(item -> {
            if ("dir".equals(item.type)) {
                currentPath = item.path;
                loadDir();
            } else {
                Intent i = new Intent(this, EditorActivity.class);
                i.putExtra("owner", owner);
                i.putExtra("repo", repo);
                i.putExtra("branch", branch);
                i.putExtra("path", item.path);
                i.putExtra("sha", item.sha);
                startActivity(i);
            }
        });
        b.rvFiles.setLayoutManager(new LinearLayoutManager(this));
        b.rvFiles.setAdapter(adapter);

        b.btnUpDir.setOnClickListener(v -> {
            if (currentPath.contains("/")) currentPath = currentPath.substring(0, currentPath.lastIndexOf("/"));
            else currentPath = "";
            loadDir();
        });

        b.tvBranchChip.setOnClickListener(v -> showBranchPicker());
        b.btnNewFile.setOnClickListener(v -> showNewFileDialog());
        b.btnImportFile.setOnClickListener(v -> filePicker.launch(new String[]{"*/*"}));
        b.btnImportZip.setOnClickListener(v -> zipPicker.launch(new String[]{"application/zip", "application/octet-stream", "*/*"}));

        b.tabIssues.setOnClickListener(v -> {
            Intent i = new Intent(this, IssuesActivity.class);
            i.putExtra("owner", owner); i.putExtra("repo", repo); startActivity(i);
        });
        b.tabPrs.setOnClickListener(v -> {
            Intent i = new Intent(this, PrListActivity.class);
            i.putExtra("owner", owner); i.putExtra("repo", repo); startActivity(i);
        });
        b.tabActions.setOnClickListener(v -> {
            Intent i = new Intent(this, ActionRunDetailActivity.class);
            i.putExtra("owner", owner); i.putExtra("repo", repo); startActivity(i);
        });

        loadDir();
    }

    private void uploadSingleFile(Uri uri) {
        String name = getFileName(uri);
        String targetPath = currentPath.isEmpty() ? name : currentPath + "/" + name;
        Toast.makeText(this, "Uploading " + name + "...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                byte[] bytes = readAllBytes(is);
                String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                String existingSha = fetchExistingSha(targetPath);
                Response<ResponseBody> res = ApiClient.get(this).updateFile(
                        owner, repo, targetPath,
                        new GitHubModels.FileUpdateRequest("Import " + name + " via PocketIDE", b64, existingSha, branch)
                ).execute();
                runOnUiThread(() -> {
                    if (res.isSuccessful()) {
                        Toast.makeText(this, "Uploaded: " + name, Toast.LENGTH_SHORT).show();
                        loadDir();
                    } else {
                        Toast.makeText(this, "Upload failed (" + res.code() + ")", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Error: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private void importZipToRepo(Uri uri) {
        Toast.makeText(this, "Extracting & pushing ZIP files...", Toast.LENGTH_LONG).show();
        new Thread(() -> {
            int uploaded = 0;
            try (InputStream is = getContentResolver().openInputStream(uri);
                 ZipInputStream zis = new ZipInputStream(new BufferedInputStream(is))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    String entryName = entry.getName().replaceAll("^/+", "");
                    if (entryName.isEmpty() || entryName.startsWith("__MACOSX/")) continue;
                    String targetPath = currentPath.isEmpty() ? entryName : currentPath + "/" + entryName;
                    byte[] bytes = readAllBytes(zis);
                    String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                    String sha = fetchExistingSha(targetPath);
                    Response<ResponseBody> res = ApiClient.get(this).updateFile(
                            owner, repo, targetPath,
                            new GitHubModels.FileUpdateRequest("Import " + entryName + " from ZIP", b64, sha, branch)
                    ).execute();
                    if (res.isSuccessful()) uploaded++;
                }
                int count = uploaded;
                runOnUiThread(() -> {
                    Toast.makeText(this, "ZIP Import complete! " + count + " files pushed.", Toast.LENGTH_LONG).show();
                    loadDir();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "ZIP Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private String fetchExistingSha(String path) {
        try {
            Response<GitHubModels.RepoContent> r = ApiClient.get(this).getFileContent(owner, repo, path, branch).execute();
            if (r.isSuccessful() && r.body() != null) return r.body().sha;
        } catch (Exception ignored) {}
        return null;
    }

    private byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int len;
        while ((len = is.read(buf)) != -1) bos.write(buf, 0, len);
        return bos.toByteArray();
    }

    private String getFileName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        return "imported_file.txt";
    }

    private void loadDir() {
        b.tvPath.setText(repo + "/" + currentPath);
        ApiClient.get(this).getDirContents(owner, repo, currentPath, branch)
                .enqueue(new Callback<List<GitHubModels.RepoContent>>() {
                    @Override
                    public void onResponse(Call<List<GitHubModels.RepoContent>> call, Response<List<GitHubModels.RepoContent>> res) {
                        if (!isFinishing() && res.isSuccessful() && res.body() != null) adapter.submit(res.body());
                    }
                    @Override public void onFailure(Call<List<GitHubModels.RepoContent>> call, Throwable t) {}
                });
    }

    private void showBranchPicker() {
        ApiClient.get(this).getBranches(owner, repo).enqueue(new Callback<List<GitHubModels.Branch>>() {
            @Override
            public void onResponse(Call<List<GitHubModels.Branch>> call, Response<List<GitHubModels.Branch>> res) {
                if (isFinishing() || !res.isSuccessful() || res.body() == null) return;
                String[] names = new String[res.body().size()];
                for (int i = 0; i < res.body().size(); i++) names[i] = res.body().get(i).name;
                new AlertDialog.Builder(RepoDetailActivity.this)
                        .setTitle("Select Branch")
                        .setItems(names, (d, which) -> {
                            branch = names[which];
                            b.tvBranchChip.setText(branch + " ▾");
                            currentPath = "";
                            loadDir();
                        }).show();
            }
            @Override public void onFailure(Call<List<GitHubModels.Branch>> call, Throwable t) {}
        });
    }

    private void showNewFileDialog() {
        EditText et = new EditText(this);
        et.setHint("e.g. MainActivity.java");
        et.setPadding(48, 32, 48, 32);
        new AlertDialog.Builder(this)
                .setTitle("Create New File")
                .setView(et)
                .setPositiveButton("Open Editor", (d, w) -> {
                    String fn = et.getText().toString().trim();
                    if (fn.isEmpty()) return;
                    String full = currentPath.isEmpty() ? fn : currentPath + "/" + fn;
                    Intent i = new Intent(this, EditorActivity.class);
                    i.putExtra("owner", owner); i.putExtra("repo", repo);
                    i.putExtra("branch", branch); i.putExtra("path", full); i.putExtra("sha", "");
                    startActivity(i);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
