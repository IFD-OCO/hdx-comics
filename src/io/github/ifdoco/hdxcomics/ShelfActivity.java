package io.github.ifdoco.hdxcomics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.GridView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Ordinary launcher activity; handles only the book the user selects. */
public final class ShelfActivity extends Activity {
    private static final int READ = 1;
    private static final String KINDLE = "com.amazon.kindle";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Shelf shelf;
    private Covers covers;
    private Rows rows;
    private static final String[] SORT_NAMES = {"Recent", "Title", "Added"};
    private TextView status, sortAction;
    private int sort;
    private GridView list;
    private List<Book> books = Collections.emptyList();
    private int epoch;
    private Future<?> pending;
    private File failedBook;
    private String failure;

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        shelf = new Shelf(this);
        covers = new Covers(getCacheDir());
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        TextView heading = new TextView(this);
        heading.setText(R.string.app_name);
        heading.setTextSize(24);
        heading.setPadding(dp(16),dp(12),dp(16),dp(4));
        root.addView(heading);
        status = new TextView(this);
        status.setPadding(dp(16),0,dp(16),dp(8));
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        sort = getSharedPreferences("shelf-options", MODE_PRIVATE).getInt("sort", Book.RECENT);
        if (sort < Book.RECENT || sort > Book.ADDED) sort = Book.RECENT;
        sortAction = new TextView(this);
        sortAction.setText("Sort: " + SORT_NAMES[sort]);
        sortAction.setGravity(Gravity.CENTER);
        sortAction.setPadding(dp(12), 0, dp(16), 0);
        sortAction.setMinHeight(dp(48));
        sortAction.setFocusable(true);
        sortAction.setOnClickListener(v -> chooseSort());
        controls.addView(sortAction);
        root.addView(controls);
        list = new GridView(this);
        list.setNumColumns(columns(getResources().getDisplayMetrics().widthPixels));
        list.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        list.setHorizontalSpacing(dp(10));
        list.setVerticalSpacing(dp(14));
        list.setPadding(dp(12),dp(8),dp(12),dp(16));
        list.setClipToPadding(false);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int n = columns(r - l);
            if (r > l && n != list.getNumColumns()) list.setNumColumns(n);
        });
        rows = new Rows();
        list.setAdapter(rows);
        list.setOnItemClickListener((parent, view, pos, id) -> open(books.get(pos)));
        list.setOnItemLongClickListener((parent, view, pos, id) -> {
            offerKindle(books.get(pos).file, "Open this book in Kindle instead?");
            return true;
        });
        list.setRecyclerListener(row -> covers.unbind(((Holder)row.getTag()).cover));
        root.addView(list, new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        if (failedBook != null) {
            File file = failedBook;
            failedBook = null;
            offerKindle(file, failure == null ? "HDX Comics could not read this book." : failure);
        }
    }

    private void cancel() {
        epoch++;
        if (pending != null) { pending.cancel(true); pending = null; }
    }

    @Override protected void onPause() { cancel(); super.onPause(); }
    @Override protected void onDestroy() {
        cancel();
        worker.shutdownNow();
        covers.release();
        super.onDestroy();
    }

    private void chooseSort() {
        new AlertDialog.Builder(this).setTitle("Sort books")
                .setSingleChoiceItems(SORT_NAMES, sort, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == sort) return;
                    sort = which;
                    getSharedPreferences("shelf-options", MODE_PRIVATE).edit().putInt("sort", sort).apply();
                    sortAction.setText("Sort: " + SORT_NAMES[sort]);
                    Collections.sort(books, (a, b) -> Book.compare(a, b, sort));
                    rows.notifyDataSetChanged();
                    list.setSelection(0);
                }).setNegativeButton("Cancel", null).show();
    }

    private void refresh() {
        cancel();
        int ticket = epoch;
        status.setText("Reading the Books folder...");
        list.setEnabled(false);
        sortAction.setEnabled(false);
        final int order = sort;
        pending = worker.submit(() -> {
            try {
                List<Book> result = shelf.scan(order);
                runOnUiThread(() -> {
                    if (ticket != epoch || isFinishing()) return;
                    books = result;
                    rows.notifyDataSetChanged();
                    list.setEnabled(true);
                    sortAction.setEnabled(true);
                    status.setText(books.isEmpty()
                            ? "Put AZW3, AZW, MOBI or PDF files in Books or one folder below it."
                            : "Tap a book to read. Touch and hold for Kindle.");
                });
            } catch (IOException | SecurityException unavailable) {
                runOnUiThread(() -> {
                    if (ticket != epoch || isFinishing()) return;
                    books = Collections.emptyList();
                    rows.notifyDataSetChanged();
                    status.setText("The Books folder is not available.");
                });
            }
        });
    }

    private void open(Book book) {
        if ("pdf".equals(book.fmt)) { offerKindle(book.file,"HDX Comics does not read PDFs."); return; }
        cancel();
        int ticket = epoch;
        status.setText("Checking pages...");
        list.setEnabled(false);
        sortAction.setEnabled(false);
        pending = worker.submit(() -> {
            AzwPages found = null;
            try {
                if (Shelf.allowed(book.file)) found = AzwPages.open(book.file);
            } catch (IOException | SecurityException unreadable) { /* offer fallback below */ }
            final AzwPages pages = found;
            runOnUiThread(() -> {
                if (ticket != epoch || isFinishing()) return;
                list.setEnabled(true);
                sortAction.setEnabled(true);
                status.setText("Tap a book to read. Touch and hold for Kindle.");
                if (pages == null) {
                    offerKindle(book.file,"HDX Comics could not read this book as a DRM-free JPEG comic.");
                    return;
                }
                try {
                    startActivityForResult(ReaderActivity.intent(this, book.file, book.title, pages), READ);
                    overridePendingTransition(0,0);
                } catch (RuntimeException unavailable) {
                    offerKindle(book.file,"HDX Comics could not open the reader.");
                }
            });
        });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == READ && result == RESULT_FIRST_USER && data != null) {
            String path = data.getStringExtra("file");
            if (path != null) {
                failedBook = new File(path);
                failure = data.getStringExtra("reason");
            }
        }
    }

    private void offerKindle(File file, String message) {
        new AlertDialog.Builder(this).setTitle(file.getName()).setMessage(message)
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Open in Kindle",(dialog,which) -> openKindle(file)).show();
    }

    private void openKindle(File file) {
        try {
            if (!Shelf.allowed(file)) throw new IOException();
            Intent i = new Intent(Intent.ACTION_VIEW).setPackage(KINDLE)
                    .setDataAndType(BookProvider.forBook(file), Book.mime(file))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // Some stock KitKat Kindle builds only advertise file:// for sideloaded books.
            if (Build.VERSION.SDK_INT == 19 && i.resolveActivity(getPackageManager()) == null) {
                i = new Intent(Intent.ACTION_VIEW).setPackage(KINDLE)
                        .setDataAndType(Uri.fromFile(file), Book.mime(file));
            }
            startActivity(i);
        } catch (IOException | RuntimeException unavailable) {
            Toast.makeText(this,"Kindle could not open this file. If it is in your Kindle library, open it there.",
                    Toast.LENGTH_LONG).show();
        }
    }

    // Same as the shelf this reader came from: three covers across, four on wide screens.
    private static int columns(int pixels) { return pixels >= 1500 ? 4 : 3; }

    private static final class Holder {
        ImageView cover;
        android.widget.ProgressBar bar;
        TextView title, detail;
    }

    private final class Rows extends BaseAdapter {
        public int getCount() { return books.size(); }
        public Book getItem(int i) { return books.get(i); }
        public long getItemId(int i) { return i; }

        public View getView(int i, View old, ViewGroup parent) {
            int n = Math.max(1, list.getNumColumns());
            int width = Math.max(dp(60), (parent.getWidth() - list.getPaddingLeft() - list.getPaddingRight()
                    - dp(10) * (n - 1)) / n);
            Holder h;
            if (old == null) {
                LinearLayout tile = new LinearLayout(ShelfActivity.this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setLayoutParams(new AbsListView.LayoutParams(-1,-2));
                h = new Holder();
                h.cover = new ImageView(ShelfActivity.this);
                h.cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
                h.cover.setBackgroundColor(0xFF1E2228);
                tile.addView(h.cover, new LinearLayout.LayoutParams(-1, width * 3 / 2));
                h.bar = new android.widget.ProgressBar(ShelfActivity.this, null,
                        android.R.attr.progressBarStyleHorizontal);
                h.bar.setIndeterminate(false);
                tile.addView(h.bar, new LinearLayout.LayoutParams(-1, dp(4)));
                h.title = new TextView(ShelfActivity.this);
                h.title.setTextSize(15);
                h.title.setTextColor(Color.WHITE);
                h.title.setMaxLines(2);
                h.title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                h.title.setPadding(0,dp(6),0,0);
                tile.addView(h.title);
                h.detail = new TextView(ShelfActivity.this);
                h.detail.setTextSize(12);
                h.detail.setSingleLine(true);
                h.detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tile.addView(h.detail);
                tile.setTag(h);
                old = tile;
            } else h = (Holder)old.getTag();
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams)h.cover.getLayoutParams();
            if (lp.height != width * 3 / 2) { lp.height = width * 3 / 2; h.cover.setLayoutParams(lp); }
            Book book = getItem(i);
            h.bar.setVisibility(book.inProgress() ? View.VISIBLE : View.INVISIBLE);
            if (book.inProgress()) {
                h.bar.setMax(book.total);
                h.bar.setProgress(book.progress);
            }
            h.title.setText(book.title);
            h.detail.setText(book.detail);
            covers.bind(h.cover, book, width);
            return old;
        }
    }
}
