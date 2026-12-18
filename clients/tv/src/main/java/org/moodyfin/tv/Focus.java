package org.moodyfin.tv;

import java.util.List;

record Focus(int row, int column) {
    static Focus restore(List<Library.Row> rows, String rowId, String itemId, int oldRow, int oldColumn) {
        if (rows.isEmpty()) return null;
        for (int i = 0; i < rows.size(); i++) {
            Library.Row candidate = rows.get(i);
            if (!candidate.id().equals(rowId)) continue;
            for (int j = 0; j < candidate.items().size(); j++) {
                if (candidate.items().get(j).id().equals(itemId)) return new Focus(i, j);
            }
            return new Focus(i, Math.min(oldColumn, candidate.items().size() - 1));
        }
        int row = Math.min(oldRow, rows.size() - 1);
        return new Focus(row, Math.min(oldColumn, rows.get(row).items().size() - 1));
    }
}
