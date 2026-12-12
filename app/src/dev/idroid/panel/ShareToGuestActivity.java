// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Receives offline shares (ACTION_SEND / ACTION_SEND_MULTIPLE) of photos, videos,
 * audio, documents, and general files from Android apps (Gallery, Files, etc.)
 * and places them into iOS / iPadOS / macOS without internet. Keeps temporary URI
 * permissions open until the copy finishes before finishing cleanly.
 */
public final class ShareToGuestActivity extends Activity {
    private AlertDialog dialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Device device = Device.current(this);
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (!device.ios() && device != Device.MAC) {
            Toast.makeText(this, R.string.share_no_target_os, Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        List<Uri> uris = GuestShareActivity.extractUris(getIntent());
        if (uris.isEmpty()) {
            Toast.makeText(this, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        // If every item is an .ipa for iOS/iPadOS, hand off to InstallActivity.
        if (device.ios() && allIpas(uris)) {
            Intent install = new Intent(getIntent());
            install.setClass(this, InstallActivity.class);
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(install);
            finish();
            return;
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        row.setPadding(pad, pad, pad, pad);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.addView(new ProgressBar(this));
        TextView tv = new TextView(this);
        tv.setText(getString(R.string.share_send_to_ios_label) + "…");
        tv.setTextColor(getColor(R.color.text_primary));
        tv.setPadding(pad, 0, 0, 0);
        row.addView(tv);

        dialog = new AlertDialog.Builder(this, R.style.Idroid_Dialog)
                .setView(row)
                .setCancelable(false)
                .show();

        new Thread(() -> {
            GuestShare.SendResult res = null;
            String err = null;
            try {
                res = GuestShare.sendToGuest(getApplicationContext(), device, uris);
            } catch (IOException | RuntimeException e) {
                err = e.getMessage();
            }
            final GuestShare.SendResult finalRes = res;
            final String finalErr = err;
            runOnUiThread(() -> {
                if (dialog != null && dialog.isShowing()) dialog.dismiss();
                if (finalErr != null) {
                    Toast.makeText(this, getString(R.string.share_failed, finalErr), Toast.LENGTH_LONG).show();
                } else if (finalRes != null) {
                    String msg = finalRes.mediaQueued > 0
                            ? getString(R.string.share_sent_to_ios, finalRes.totalSaved, finalRes.mediaQueued)
                            : getString(R.string.share_sent_to_ios_files, finalRes.totalSaved);
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                }
                finish();
            });
        }, "share-to-guest").start();
    }

    @Override
    protected void onDestroy() {
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        super.onDestroy();
    }

    private boolean allIpas(List<Uri> uris) {
        for (Uri u : uris) {
            String name = GuestShare.resolveDisplayName(this, u);
            if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".ipa")) return false;
        }
        return true;
    }
}
