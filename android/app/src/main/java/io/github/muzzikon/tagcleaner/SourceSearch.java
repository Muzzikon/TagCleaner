// SPDX-License-Identifier: GPL-2.0-or-later
package io.github.muzzikon.tagcleaner;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Comparator;

public final class SourceSearch extends Activity {
    private ReleaseCatalog request;
    private AlertDialog current;
    private String artist, title;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        artist = getIntent().getStringExtra("artist");
        title = getIntent().getStringExtra("title");
        if (artist == null || title == null || artist.trim().isEmpty() || title.trim().isEmpty()
                || artist.length() > 250 || title.length() > 250) {
            finish();
            return;
        }
        setContentView(new android.view.View(this));
        show(dialog("Поиск публикаций").setMessage(artist + " — " + title +
                "\n\nОтправить исполнителя и название в SoundCloud? Проверим до трёх совпадений и условия раздачи.")
                .setPositiveButton("Найти", (d,w) -> search()));
    }

    private AlertDialog.Builder dialog(String caption) {
        return new AlertDialog.Builder(this).setTitle(caption)
                .setOnCancelListener(d -> finish()).setNegativeButton("Закрыть", (d,w) -> finish());
    }

    private void show(AlertDialog.Builder builder) {
        if (current != null) current.dismiss();
        current = builder.show();
    }

    private void search() {
        show(dialog("Проверяем SoundCloud").setMessage(artist + " — " + title)
                .setNegativeButton("Остановить", (d,w) -> finish()));
        ReleaseCatalog task = new ReleaseCatalog(getCacheDir());
        request = task;
        new Thread(() -> {
            var results = new ArrayList<JSONObject>();
            boolean failed = false;
            try {
                var module = Documents.sharedModule(getApplicationContext());
                JSONArray links = task.publicationLinks(getApplicationContext(), artist, title);
                for (int i = 0; i < links.length() && !task.stopped(); i++) {
                    try {
                        String link = links.getString(i);
                        String value = module.callAttr("publication_offer", task.publication(link), link, artist, title).toString();
                        if (!value.equals("null")) results.add(new JSONObject(value));
                    } catch (Exception error) { failed = true; }
                }
            } catch (Exception error) { failed = true; }
            results.sort(Comparator.comparingInt(o -> o.optInt("priority")));
            boolean incomplete = failed;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && !task.stopped()) list(results, incomplete);
            });
        }, "Public metadata").start();
    }

    private void list(ArrayList<JSONObject> results, boolean incomplete) {
        if (results.isEmpty()) {
            show(dialog("SoundCloud").setMessage(incomplete ? "Не удалось прочитать страницы. Проверьте доступ к SoundCloud."
                : "Точного совпадения версии не найдено. Попробуйте поиск на сайте.")
                .setPositiveButton("На сайт", (d,w) -> open("https://soundcloud.com/search/sounds?q="+Uri.encode(artist+" "+title))));
            return;
        }
        String[] labels = new String[results.size()];
        for (int i = 0; i < results.size(); i++) {
            JSONObject result = results.get(i);
            labels[i] = result.optString("caption") + "\n" + Uri.parse(result.optString("url")).getPathSegments().get(0);
        }
        show(dialog(incomplete ? "Прочитана часть страниц" : "Публикации SoundCloud").setItems(labels, (d,i) -> {
            JSONObject result = results.get(i);
            show(dialog("Сведения о публикации").setMessage(result.optString("text"))
                    .setNeutralButton("К списку", (a,b) -> list(results, incomplete))
                    .setPositiveButton("На сайт", (a,b) -> open(result.optString("url"))));
        }));
    }

    private void open(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (android.content.ActivityNotFoundException e) {
            android.widget.Toast.makeText(this,"Браузер недоступен",android.widget.Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    @Override protected void onDestroy() {
        if (request != null) request.stop();
        if (current != null) current.dismiss();
        super.onDestroy();
    }
}
