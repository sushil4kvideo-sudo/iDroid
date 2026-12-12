// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Offline bidirectional media and file hub between Android and the guest OS
 * (iOS / iPadOS / macOS).
 */
public final class GuestShareActivity extends Activity {
    private static final int REQ_PICK_MEDIA = 101;
    private static final int REQ_PICK_FILES = 102;
    private static final int REQ_SAVE_AS = 103;
    private static final int REQ_CONNECT_FOLDER = 104;

    private Ui ui;
    private int WHITE, GREY, GREEN, CARD;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(48) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / (256 * 1024));
        }
    };

    private Device device;
    private GuestShare.Category category = GuestShare.Category.ALL;
    private List<GuestShare.Item> allItems = Collections.emptyList();
    private final Set<String> selectedPaths = new LinkedHashSet<>();
    private boolean scanning = true;
    private boolean transferring;
    private GuestShare.Item pendingSaveAsItem;

    private LinearLayout body;
    private ScrollView scroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowBrightness.apply(this);
        ui = new Ui(this);
        WHITE = ui.textPrimary;
        GREY = ui.textSecondary;
        GREEN = ui.ok;
        CARD = ui.card;
        device = Device.current(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(12), dp(16), dp(4));

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(34);
        back.setTextColor(GREEN);
        back.setPadding(dp(8), 0, dp(12), dp(4));
        back.setContentDescription(getString(R.string.back));
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = new TextView(this);
        title.setText(R.string.share_title);
        title.setTextSize(26);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView refresh = new TextView(this);
        refresh.setText("↻");
        refresh.setTextSize(22);
        refresh.setTextColor(GREEN);
        refresh.setPadding(dp(12), dp(4), dp(8), dp(4));
        refresh.setContentDescription(getString(R.string.retry));
        refresh.setOnClickListener(v -> reload());
        bar.addView(refresh);

        root.addView(bar);

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(body);
        ui.column(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        setContentView(root);
        reload();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    private void reload() {
        scanning = true;
        render();
        final Device target = device;
        io.execute(() -> {
            try {
                GuestShare.syncLinkedFolders(getApplicationContext(), target);
            } catch (IOException | RuntimeException ignored) { }
            List<GuestShare.Item> found = GuestShare.listGuestItems(getApplicationContext(), target);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                allItems = found;
                scanning = false;
                render();
            });
        });
    }

    private List<GuestShare.Item> filteredItems() {
        if (category == GuestShare.Category.ALL) return allItems;
        List<GuestShare.Item> out = new ArrayList<>();
        for (GuestShare.Item it : allItems) {
            if (category == GuestShare.Category.MEDIA && it.isMedia) out.add(it);
            else if (category == GuestShare.Category.FILES && !it.isMedia) out.add(it);
        }
        return out;
    }

    private List<GuestShare.Item> selectedItems() {
        List<GuestShare.Item> out = new ArrayList<>();
        for (GuestShare.Item it : allItems) {
            if (selectedPaths.contains(it.file.getPath())) out.add(it);
        }
        return out;
    }

    private void render() {
        body.removeAllViews();

        // Android -> iOS card
        LinearLayout sendCard = ui.card(body, getString(R.string.share_send_to_ios_label));
        List<Uri> connectedFolders = GuestShare.linkedFolders(this);
        String folderDetail;
        if (connectedFolders.isEmpty()) {
            folderDetail = getString(R.string.share_connect_folder_detail, device.system);
        } else {
            StringBuilder names = new StringBuilder();
            for (Uri u : connectedFolders) {
                if (names.length() > 0) names.append(", ");
                names.append(GuestShare.folderLabel(u));
            }
            folderDetail = getString(R.string.share_folder_connected, names.toString());
        }
        ui.row(sendCard, getString(R.string.share_connect_folder), folderDetail,
                v -> onConnectFolderTapped(connectedFolders));
        ui.row(sendCard, getString(R.string.share_send_media),
                getString(R.string.share_detail, device.system), v -> pickMediaToSend());
        ui.row(sendCard, getString(R.string.share_send_files),
                getString(R.string.share_send_to_ios_label) + " (" + device.system + ")",
                v -> pickFilesToSend());

        if (transferring) {
            LinearLayout progRow = new LinearLayout(this);
            progRow.setGravity(Gravity.CENTER_VERTICAL);
            progRow.setPadding(0, dp(16), 0, dp(8));
            ProgressBar pb = new ProgressBar(this);
            progRow.addView(pb, new LinearLayout.LayoutParams(dp(24), dp(24)));
            TextView tv = ui.label(progRow, getString(R.string.share_scanning, device.system), 14, GREEN);
            tv.setPadding(dp(12), 0, 0, 0);
            body.addView(progRow);
        }

        // Filter pills
        LinearLayout filters = new LinearLayout(this);
        filters.setPadding(0, dp(20), 0, dp(4));
        filterPill(filters, R.string.share_filter_all, GuestShare.Category.ALL);
        filterPill(filters, R.string.share_filter_media, GuestShare.Category.MEDIA);
        filterPill(filters, R.string.share_filter_files, GuestShare.Category.FILES);
        body.addView(filters);

        // Selection batch action bar
        List<GuestShare.Item> chosen = selectedItems();
        if (!chosen.isEmpty()) {
            LinearLayout selCard = ui.card(body, getString(R.string.share_selected_count, chosen.size()));
            LinearLayout actions = new LinearLayout(this);
            actions.setPadding(dp(12), dp(10), dp(12), dp(10));
            actions.setGravity(Gravity.CENTER_VERTICAL);
            Button saveBtn = ui.button(actions, getString(R.string.share_save_device), v -> saveMultiple(chosen));
            saveBtn.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button shareBtn = ui.button(actions, getString(R.string.share_offline_send),
                    v -> GuestShare.shareOffline(this, chosen));
            shareBtn.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button clearBtn = ui.button(actions, getString(R.string.share_clear_selection), v -> {
                selectedPaths.clear();
                render();
            });
            actions.addView(new View(this), new LinearLayout.LayoutParams(dp(4), 1));
            selCard.addView(actions);
            // Adjust margins added by ui.button cleanly
            ((LinearLayout.LayoutParams) saveBtn.getLayoutParams()).topMargin = 0;
            ((LinearLayout.LayoutParams) shareBtn.getLayoutParams()).topMargin = 0;
            ((LinearLayout.LayoutParams) clearBtn.getLayoutParams()).topMargin = 0;
        }

        // Guest items card
        List<GuestShare.Item> shown = filteredItems();
        String heading = getString(R.string.share_from_guest_heading, device.system)
                + (scanning ? "" : " · " + getString(R.string.share_loading_more, shown.size()));
        LinearLayout listCard = ui.card(body, heading);

        if (scanning && allItems.isEmpty()) {
            LinearLayout loading = new LinearLayout(this);
            loading.setGravity(Gravity.CENTER_VERTICAL);
            loading.setPadding(dp(16), dp(18), dp(16), dp(18));
            loading.addView(new ProgressBar(this), new LinearLayout.LayoutParams(dp(24), dp(24)));
            TextView lbl = ui.label(loading, getString(R.string.share_scanning, device.system), 14, GREY);
            lbl.setPadding(dp(12), 0, 0, 0);
            listCard.addView(loading);
            return;
        }

        if (shown.isEmpty()) {
            TextView empty = ui.label(listCard, getString(R.string.share_empty, device.system, device.kind), 14, GREY);
            empty.setPadding(dp(16), dp(18), dp(16), dp(18));
            return;
        }

        for (int i = 0; i < shown.size(); i++) {
            addItemRow(listCard, shown.get(i), i > 0);
        }
    }

    private void filterPill(LinearLayout row, int labelRes, GuestShare.Category target) {
        boolean active = category == target;
        TextView pill = new TextView(this);
        pill.setText(labelRes);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        pill.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        pill.setTextColor(active ? 0xFF000000 : WHITE);
        pill.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(active ? GREEN : CARD);
        pill.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        pill.setOnClickListener(v -> {
            if (category != target) {
                category = target;
                render();
            }
        });
        row.addView(pill, lp);
    }

    private void addItemRow(LinearLayout group, GuestShare.Item item, boolean divider) {
        if (divider) {
            View line = new View(this);
            line.setBackgroundColor(ui.line);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
            lp.leftMargin = dp(76);
            group.addView(line, lp);
        }
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(12), dp(10), dp(12), dp(10));
        r.setMinimumHeight(dp(64));

        final String path = item.file.getPath();
        boolean isSelected = selectedPaths.contains(path);

        if (item.isMedia) {
            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            GradientDrawable frame = new GradientDrawable();
            frame.setColor(0xFF2C2C2E);
            frame.setCornerRadius(dp(8));
            thumb.setBackground(frame);
            thumb.setClipToOutline(true);
            thumb.setContentDescription(item.name);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(48), dp(48));
            tlp.rightMargin = dp(12);
            r.addView(thumb, tlp);

            Bitmap cached = thumbs.get(path);
            if (cached != null && !cached.isRecycled()) {
                thumb.setImageBitmap(cached);
            } else {
                thumb.setTag(path);
                final int px = dp(96);
                io.execute(() -> {
                    Bitmap bmp = GuestShare.loadThumbnail(item, px);
                    if (bmp != null) {
                        thumbs.put(path, bmp);
                        main.post(() -> {
                            if (path.equals(thumb.getTag()) && !isDestroyed()) {
                                thumb.setImageBitmap(bmp);
                            }
                        });
                    }
                });
            }
        } else {
            TextView badge = new TextView(this);
            badge.setGravity(Gravity.CENTER);
            badge.setText(item.mime.startsWith("audio/") ? "AUD"
                    : item.mime.equals("application/pdf") ? "PDF" : "FILE");
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextColor(GREEN);
            GradientDrawable frame = new GradientDrawable();
            frame.setColor(0xFF2C2C2E);
            frame.setCornerRadius(dp(8));
            badge.setBackground(frame);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(48), dp(48));
            blp.rightMargin = dp(12);
            r.addView(badge, blp);
        }

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = ui.label(texts, item.name, 15, WHITE);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        ui.label(texts, item.sourceLabel + " · " + Setup.bytes(item.size), 12, GREY);
        r.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        CheckBox box = new CheckBox(this);
        box.setChecked(isSelected);
        box.setOnCheckedChangeListener((b, checked) -> {
            if (checked) selectedPaths.add(path);
            else selectedPaths.remove(path);
            render();
        });
        r.addView(box);

        r.setOnClickListener(v -> {
            if (!selectedPaths.isEmpty()) {
                if (selectedPaths.contains(path)) selectedPaths.remove(path);
                else selectedPaths.add(path);
                render();
            } else {
                showItemActions(item);
            }
        });
        r.setOnLongClickListener(v -> {
            if (selectedPaths.contains(path)) selectedPaths.remove(path);
            else selectedPaths.add(path);
            render();
            return true;
        });

        group.addView(r);
    }

    private void showItemActions(GuestShare.Item item) {
        String[] actions = new String[] {
                getString(R.string.share_save_device),
                getString(R.string.share_save_as),
                getString(R.string.share_offline_send)
        };
        new AlertDialog.Builder(this, R.style.Idroid_Dialog)
                .setTitle(item.name)
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        if (Build.VERSION.SDK_INT >= 29) saveSingleToMediaStore(item);
                        else launchSaveAs(item);
                    } else if (which == 1) {
                        launchSaveAs(item);
                    } else if (which == 2) {
                        GuestShare.shareOffline(this, Collections.singletonList(item));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void launchSaveAs(GuestShare.Item item) {
        pendingSaveAsItem = item;
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(item.mime)
                .putExtra(Intent.EXTRA_TITLE, item.name);
        startActivityForResult(create, REQ_SAVE_AS);
    }

    private void saveSingleToMediaStore(GuestShare.Item item) {
        saveMultiple(Collections.singletonList(item));
    }

    private void saveMultiple(List<GuestShare.Item> items) {
        if (Build.VERSION.SDK_INT < 29) {
            launchSaveAs(items.get(0));
            return;
        }
        transferring = true;
        render();
        io.execute(() -> {
            int ok = 0;
            String err = null;
            for (GuestShare.Item it : items) {
                try {
                    if (GuestShare.saveToAndroidMediaStore(getApplicationContext(), it) != null) ok++;
                } catch (IOException | RuntimeException e) {
                    err = e.getMessage();
                    break;
                }
            }
            final int savedCount = ok;
            final String finalErr = err;
            main.post(() -> {
                transferring = false;
                if (!isDestroyed()) render();
                if (finalErr != null) {
                    Toast.makeText(this, getString(R.string.share_failed, finalErr), Toast.LENGTH_LONG).show();
                } else {
                    String what = items.size() == 1 ? items.get(0).name : savedCount + " items";
                    Toast.makeText(this, getString(R.string.share_saved_to_android, what), Toast.LENGTH_LONG).show();
                    selectedPaths.clear();
                    if (!isDestroyed()) render();
                }
            });
        });
    }

    private void onConnectFolderTapped(List<Uri> existing) {
        if (existing.isEmpty()) {
            launchConnectFolder();
            return;
        }
        String[] choices = new String[] {
                getString(R.string.share_folder_sync_now),
                getString(R.string.share_folder_change),
                getString(R.string.share_folder_disconnect)
        };
        new AlertDialog.Builder(this, R.style.Idroid_Dialog)
                .setTitle(R.string.share_folder_actions_title)
                .setItems(choices, (d, which) -> {
                    if (which == 0) {
                        syncConnectedFolderNow();
                    } else if (which == 1) {
                        launchConnectFolder();
                    } else if (which == 2) {
                        GuestShare.clearLinkedFolders(getApplicationContext());
                        render();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void launchConnectFolder() {
        try {
            startActivityForResult(GuestShare.connectPhotosFolderIntent(), REQ_CONNECT_FOLDER);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.ipa_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    private void syncConnectedFolderNow() {
        transferring = true;
        render();
        io.execute(() -> {
            GuestShare.SendResult sr = null;
            String err = null;
            try {
                sr = GuestShare.syncLinkedFolders(getApplicationContext(), device);
            } catch (IOException | RuntimeException e) {
                err = e.getMessage();
            }
            final GuestShare.SendResult res = sr;
            final String finalErr = err;
            main.post(() -> {
                transferring = false;
                if (!isDestroyed()) reload();
                if (finalErr != null) {
                    Toast.makeText(this, getString(R.string.share_failed, finalErr), Toast.LENGTH_LONG).show();
                } else if (res != null && res.totalSaved > 0) {
                    Toast.makeText(this, getString(R.string.share_folder_synced, res.totalSaved, device.system),
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, R.string.share_folder_up_to_date, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void pickMediaToSend() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                Intent pick = new Intent(MediaStore.ACTION_PICK_IMAGES)
                        .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit());
                startActivityForResult(pick, REQ_PICK_MEDIA);
                return;
            } catch (RuntimeException ignored) { }
        }
        Intent doc = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"image/*", "video/*"})
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(doc, REQ_PICK_MEDIA);
    }

    private void pickFilesToSend() {
        Intent doc = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(doc, REQ_PICK_FILES);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.ipa_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == REQ_SAVE_AS && data.getData() != null && pendingSaveAsItem != null) {
            final GuestShare.Item item = pendingSaveAsItem;
            final Uri dst = data.getData();
            pendingSaveAsItem = null;
            transferring = true;
            render();
            io.execute(() -> {
                String err = null;
                try {
                    GuestShare.saveToUri(getApplicationContext(), item, dst);
                } catch (IOException | RuntimeException e) {
                    err = e.getMessage();
                }
                final String finalErr = err;
                main.post(() -> {
                    transferring = false;
                    if (!isDestroyed()) render();
                    if (finalErr != null) {
                        Toast.makeText(this, getString(R.string.share_failed, finalErr), Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(this, getString(R.string.share_saved_to_android, item.name), Toast.LENGTH_LONG).show();
                    }
                });
            });
            return;
        }

        if (request == REQ_CONNECT_FOLDER && data.getData() != null) {
            GuestShare.addLinkedFolder(getApplicationContext(), data.getData());
            syncConnectedFolderNow();
            return;
        }

        if (request == REQ_PICK_MEDIA || request == REQ_PICK_FILES) {
            List<Uri> uris = extractUris(data);
            if (uris.isEmpty()) return;
            transferring = true;
            render();
            io.execute(() -> {
                GuestShare.SendResult sr = null;
                String err = null;
                try {
                    sr = GuestShare.sendToGuest(getApplicationContext(), device, uris);
                } catch (IOException | RuntimeException e) {
                    err = e.getMessage();
                }
                final GuestShare.SendResult res = sr;
                final String finalErr = err;
                main.post(() -> {
                    transferring = false;
                    if (!isDestroyed()) reload();
                    if (finalErr != null) {
                        Toast.makeText(this, getString(R.string.share_failed, finalErr), Toast.LENGTH_LONG).show();
                    } else if (res != null) {
                        String msg = res.mediaQueued > 0
                                ? getString(R.string.share_sent_to_ios, res.totalSaved, res.mediaQueued)
                                : getString(R.string.share_sent_to_ios_files, res.totalSaved);
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    }
                });
            });
        }
    }

    static List<Uri> extractUris(Intent data) {
        List<Uri> out = new ArrayList<>();
        if (data == null) return out;
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null && !out.contains(u)) out.add(u);
            }
        }
        Uri single = data.getData();
        if (single != null && !out.contains(single)) out.add(single);
        ArrayList<Uri> extra = data.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
        if (extra != null) {
            for (Uri u : extra) if (u != null && !out.contains(u)) out.add(u);
        }
        Uri singleStream = data.getParcelableExtra(Intent.EXTRA_STREAM);
        if (singleStream != null && !out.contains(singleStream)) out.add(singleStream);
        return out;
    }

    private int dp(float v) {
        return ui.dp(v);
    }
}
