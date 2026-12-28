package com.gametranslator;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 인식기가 읽은 줄을 번역하기 좋게 잇거나 나눈다. */
final class Lines {
    static final class Line {
        final String text;
        final int left, top, right, bottom;

        Line(String text, int left, int top, int right, int bottom) {
            this.text = text;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        int height() {
            return bottom - top;
        }
    }

    private Lines() {
    }

    /** 화면 폭 때문에 꺾인 줄은 잇고, 선택지처럼 따로인 줄은 줄바꿈으로 나눈다. width는 읽은 이미지의 폭이다. */
    static String join(List<Line> lines, int width, boolean chinese) {
        if (lines.isEmpty()) return "";
        List<List<Line>> rows = rows(lines, chinese ? "" : " ");
        int limit = 0, start = Integer.MAX_VALUE, count = 0;
        boolean capitals = !chinese;
        for (List<Line> row : rows) {
            for (Line line : row) {
                limit = Math.max(limit, line.right);
                start = Math.min(start, line.left);
                capitals &= Character.isUpperCase(line.text.charAt(0));
                count++;
            }
        }
        // 줄이 모두 영역의 절반도 못 채우거나, 영어 줄이 전부 대문자로 시작하면 목록으로 본다.
        boolean listed = limit - start < width * 0.5f || capitals && count >= 3;
        StringBuilder text = new StringBuilder();
        List<Line> above = null;
        for (List<Line> row : rows) {
            if (above != null) {
                Line last = above.get(above.size() - 1), line = row.get(0);
                float letter = (float) (line.right - line.left) / line.text.length();
                // 다음 줄 첫 단어가 들어갈 자리가 남았는데도 꺾였으면 일부러 나눈 줄이다.
                float need = letter * (chinese ? 2.5f : line.text.split("\\s")[0].length() + 2);
                boolean split = listed || above.size() > 1 || row.size() > 1 || limit - last.right > need
                        || line.top - last.bottom > 1.1f * Math.max(last.height(), line.height());
                text.append(split ? "\n" : chinese ? "" : " ");
            }
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) text.append('\n');
                text.append(row.get(i).text);
            }
            above = row;
        }
        return text.toString();
    }

    /** 위에서 아래로 줄을 세우고, 같은 높이에서 가까이 붙은 조각은 한 줄로 합친다. */
    private static List<List<Line>> rows(List<Line> lines, String glue) {
        List<Line> sorted = new ArrayList<>(lines);
        sorted.sort(Comparator.comparingInt(x -> x.top + x.bottom));
        List<List<Line>> rows = new ArrayList<>();
        for (Line line : sorted) {
            int middle = (line.top + line.bottom) / 2;
            List<Line> row = rows.isEmpty() ? null : rows.get(rows.size() - 1);
            if (row == null || middle <= row.get(0).top || middle >= row.get(0).bottom) {
                row = new ArrayList<>();
                rows.add(row);
            }
            row.add(line);
        }
        for (List<Line> row : rows) {
            row.sort(Comparator.comparingInt(x -> x.left));
            for (int i = 1; i < row.size(); ) {
                Line a = row.get(i - 1), b = row.get(i);
                if (b.left - a.right >= 1.5f * a.height()) {
                    i++;
                    continue;
                }
                row.set(i - 1, new Line(a.text + glue + b.text, a.left, Math.min(a.top, b.top),
                        Math.max(a.right, b.right), Math.max(a.bottom, b.bottom)));
                row.remove(i);
            }
        }
        return rows;
    }
}
