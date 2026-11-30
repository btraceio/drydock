package app.drydock.intellij.editorqa;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

import com.intellij.ide.util.PropertiesComponent;

import app.drydock.editorqa.EditorAskRecord;

/** Cosmetic IDE state keyed by saved exchange ID. Unsent drafts never enter this store. EDT. */
final class EditorAskCollapseState {
    private static final String KEY = "drydock.editorAsk.collapsedExchanges";
    private static final int LIMIT = 4096;
    private final PropertiesComponent properties;
    private final LinkedHashSet<String> collapsed = new LinkedHashSet<>();

    EditorAskCollapseState(PropertiesComponent properties) {
        this.properties = properties;
        List<String> stored = properties.getList(KEY);
        if (stored != null) {
            stored.stream().filter(EditorAskRecord::isId)
                    .limit(LIMIT).forEach(collapsed::add);
        }
    }

    boolean isCollapsed(String id) {
        return collapsed.contains(id);
    }

    void set(Collection<String> ids, boolean hidden) {
        boolean changed = hidden ? collapsed.addAll(ids) : collapsed.removeAll(ids);
        if (changed) {
            while (collapsed.size() > LIMIT) {
                collapsed.removeFirst();
            }
            properties.setList(KEY, List.copyOf(collapsed));
        }
    }
}
