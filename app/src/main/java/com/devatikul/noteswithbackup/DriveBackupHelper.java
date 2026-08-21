package com.devatikul.noteswithbackup;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.Scope;
import com.google.api.client.http.FileContent;
import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.drive.Drive;
import com.google.api.services.drive.DriveScopes;
import com.google.api.services.drive.model.FileList;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public class DriveBackupHelper {
    private static final String BACKUP_FILE_NAME = "notes_backup.db";
    private final AppCompatActivity activity;
    private final Executor executor = Executors.newSingleThreadExecutor();
    private Drive driveService;
    private final ActivityResultLauncher<IntentSenderRequest> authLauncher;
    private Runnable pendingAction;
    private AlertDialog progressDialog;

    public DriveBackupHelper(AppCompatActivity activity) {
        this.activity = activity;

        // Consent screen থেকে ফিরে আসার পর result handle করার জন্য launcher register
        authLauncher = activity.registerForActivityResult(
                new ActivityResultContracts.StartIntentSenderForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK) {
                        try {
                            AuthorizationResult authResult = Identity.getAuthorizationClient(activity)
                                    .getAuthorizationResultFromIntent(result.getData());
                            initDriveService(authResult);
                            if (pendingAction != null) pendingAction.run();
                        } catch (ApiException e) {
                            toast("অথরাইজেশন ব্যর্থ: " + e.getMessage());
                        }
                    } else {
                        toast("Google Drive-এ অ্যাক্সেস দিতে হবে");
                    }
                });
    }

    // PUBLIC METHODS
    public void startBackup() {
        pendingAction = this::performBackup;
        ensureAuthorized();
    }

    public void startRestore(Runnable onRestoreComplete) {
        pendingAction = () -> performRestore(onRestoreComplete);
        ensureAuthorized();
    }

    // AUTHORIZATION FLOW
    private void ensureAuthorized() {
        if (driveService != null) {
            pendingAction.run();
            return;
        }

        AuthorizationRequest authorizationRequest = AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(new Scope(DriveScopes.DRIVE_APPDATA)))
                .build();

        Identity.getAuthorizationClient(activity)
                .authorize(authorizationRequest)
                .addOnSuccessListener(authorizationResult -> {
                    if (authorizationResult.hasResolution()) {
                        try {
                            IntentSenderRequest request = new IntentSenderRequest
                                    .Builder(authorizationResult.getPendingIntent().getIntentSender())
                                    .build();
                            authLauncher.launch(request);
                        } catch (Exception e) {
                            toast("অথরাইজেশন শুরু করা যায়নি: " + e.getMessage());
                        }
                    } else {
                        initDriveService(authorizationResult);
                        pendingAction.run();
                    }
                })
                .addOnFailureListener(e -> toast("অথরাইজেশন ব্যর্থ: " + e.getMessage()));
    }

    private void initDriveService(AuthorizationResult authorizationResult) {
        String accessToken = authorizationResult.getAccessToken();

        HttpRequestInitializer requestInitializer = request ->
                request.getHeaders().setAuthorization("Bearer " + accessToken);

        driveService = new Drive.Builder(
                new NetHttpTransport(),
                GsonFactory.getDefaultInstance(),
                requestInitializer)
                .setApplicationName(activity.getString(R.string.app_name))
                .build();
    }

    // BACKUP
    private void performBackup() {
        showProgressDialog("Google Drive-এ Backup হচ্ছে...");

        executor.execute(() -> {
            try {
                File dbFile = activity.getDatabasePath("notes.db");

                com.google.api.services.drive.model.File metadata =
                        new com.google.api.services.drive.model.File();
                metadata.setName(BACKUP_FILE_NAME);

                FileContent mediaContent = new FileContent("application/x-sqlite3", dbFile);

                String existingFileId = findBackupFileId();

                if (existingFileId != null) {
                    driveService.files().update(existingFileId, null, mediaContent).execute();
                } else {
                    metadata.setParents(Collections.singletonList("appDataFolder"));
                    driveService.files().create(metadata, mediaContent).setFields("id").execute();
                }

                activity.runOnUiThread(() -> {
                    hideProgressDialog();
                    toast("ব্যাকআপ সফল হয়েছে");
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    hideProgressDialog();
                    toast("ব্যাকআপ হয়নি: " + e.getMessage());
                });
            }
        });
    }

    // RESTORE
    private void performRestore(Runnable onComplete) {
        showProgressDialog("Google Drive থেকে রিস্টোর হচ্ছে...");

        executor.execute(() -> {
            try {
                String fileId = findBackupFileId();
                if (fileId == null) {
                    activity.runOnUiThread(() -> {
                        hideProgressDialog();
                        toast("কোনো ব্যাকআপ পাওয়া যায়নি");
                    });
                    return;
                }

                File dbFile = activity.getDatabasePath("notes.db");

                try (FileOutputStream outputStream = new FileOutputStream(dbFile)) {
                    driveService.files().get(fileId).executeMediaAndDownloadTo(outputStream);
                }

                activity.runOnUiThread(() -> {
                    hideProgressDialog();
                    toast("রিস্টোর সফল হয়েছে");
                    if (onComplete != null) onComplete.run();
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    hideProgressDialog();
                    toast("রিস্টোর হয়নি: " + e.getMessage());
                });
            }
        });
    }

    private String findBackupFileId() throws Exception {
        FileList result = driveService.files().list()
                .setSpaces("appDataFolder")
                .setFields("files(id, name)")
                .execute();

        for (com.google.api.services.drive.model.File file : result.getFiles()) {
            if (file.getName().equals(BACKUP_FILE_NAME)) {
                return file.getId();
            }
        }
        return null;
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }

    private void showProgressDialog(String message) {
        View view = LayoutInflater.from(activity).inflate(R.layout.dialog_progress, null);
        TextView tvMessage = view.findViewById(R.id.tvProgressMessage);
        tvMessage.setText(message);

        progressDialog = new AlertDialog.Builder(activity)
                .setView(view)
                .setCancelable(false)
                .create();
        progressDialog.show();
    }

    private void hideProgressDialog() {
        if (progressDialog != null && progressDialog.isShowing()) {
            progressDialog.dismiss();
        }
    }
}