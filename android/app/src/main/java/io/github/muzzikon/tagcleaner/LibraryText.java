// SPDX-License-Identifier: GPL-2.0-or-later
package io.github.muzzikon.tagcleaner;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

final class LibraryText {
    private static final Pattern SYMBOLS = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern TYPE = Pattern.compile(
            "(?i)(?:\\s+(?:[-–—]\\s*)?(?:EP|Single|\\(EP\\)|\\(Single\\)))+$");

    private static final Pattern TITLE_CREDIT = Pattern.compile(
            "(?i)(?:\\b(?:feat|ft|featuring)\\.?\\s+([^()\\[\\]]+)|[\\[(]([^()\\[\\]]+?)\\s+remix[\\])])");

    static String participants(String artist, String remixer, String title) {
        StringBuilder names = new StringBuilder(artist).append(' ').append(remixer);
        var match = TITLE_CREDIT.matcher(title);
        while (match.find()) names.append(' ').append(match.group(1) != null ? match.group(1) : match.group(2));
        return key(names.toString());
    }

    static String key(String value) {
        String text = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return SYMBOLS.matcher(text.replace('ё', 'е').replace("'", "").replace("’", "")).replaceAll(" ").trim();
    }

    static boolean contains(String normalized, String[] words) {
        for (String word : words) if (!normalized.contains(word)) return false;
        return true;
    }

    static boolean repeatedType(String album) {
        return album.trim().matches("(?i).+(?:\\s+(?:[-–—]\\s*)?(?:EP|Single|\\(EP\\)|\\(Single\\))){2,}$");
    }

    private static int total(String number) {
        if (!number.matches("[0-9]{1,5}/[0-9]{1,5}")) return 0;
        return Integer.parseInt(number.substring(number.indexOf('/') + 1));
    }

    static String scope(String date, String track, String disc) {
        String year = date.matches("[0-9]{4}.*") ? date.substring(0, 4) : "";
        int discs = total(disc), count = total(track);
        String size = discs > 1 ? "Дисков · " + discs : count > 0 ? "Треков · " + count : "";
        return year.isEmpty() ? size : size.isEmpty() ? year : year + " · " + size;
    }

    static String base(String album) {
        return TYPE.matcher(album.trim()).replaceFirst("");
    }

    static String credit(String value) {
        return value.replaceAll("(?i)\\bHi\\s*,?\\s+I['’\u0060]m Ghost\\b", "Hi I'm Ghost")
                .replaceAll("(?i)\\bHi I'm Ghost(?:\\s*(?:[,;&]|\\bx\\b)\\s*Hi I'm Ghost\\b)+", "Hi I'm Ghost");
    }
}
