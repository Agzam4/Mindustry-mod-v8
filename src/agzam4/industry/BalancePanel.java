package agzam4.industry;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import agzam4.utils.Bungle;
import agzam4.utils.Prefs;
import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.TextureRegion;
import arc.input.KeyCode;
import arc.math.Mathf;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.Touchable;
import arc.scene.ui.Label;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.layout.Cell;
import arc.scene.ui.layout.Table;
import arc.util.Align;
import arc.util.Strings;
import arc.util.Time;
import mindustry.Vars;
import mindustry.gen.Icon;
import mindustry.gen.Iconc;
import mindustry.graphics.Pal;
import mindustry.type.Item;
import mindustry.type.Liquid;
import mindustry.type.UnitType;
import mindustry.ui.Styles;
import mindustry.world.Block;

/**
 * 右侧“建造规划/选中建筑”面板。
 *
 * 分组列表始终是窄竖条；点开分组后，明细按面板当前靠边位置展开：
 * 靠左右边时左右展开，靠上下边时上下展开；吸附只移动面板，不缩放尺寸。
 * 计算逻辑仍在 IndustryCalculator.calcBalance()，这里只负责展示。
 */
public class BalancePanel extends Table {

    BuildTooltip element = new BuildTooltip();

    private final Table header = new Table();
    private final Table content = new Table();
    private Cell<Table> contentCell;
    private ScrollPane detailScroll;
    private String lastActiveGroup = null;

    private final Map<TextureRegion, String> iconNames = new IdentityHashMap<>();
    private final Map<TextureRegion, String> iconKinds = new IdentityHashMap<>();

    // 右上角锚点：左右展开时保持右/左边缘，上下展开时保持上/下边缘。
    private float panelRight = Float.NaN;
    private float panelTop = Float.NaN;
    private float dragStageX;
    private float dragStageY;
    private float dragStartX;
    private float dragStartY;
    private boolean dragging;
    private boolean pendingRebuild;
    private boolean pendingRefresh;
    private boolean wasVisible;
    private boolean collapsed;

    private String activeGroup = null;
    private String expandMode = "left"; // left / right / up / down

    private String lastSignature = null;
    private final List<RowView> rowViews = new ArrayList<>();
    private boolean built;
    private String title = "";

    private static final float SNAP_DISTANCE = 64f;
    private static final float DETAIL_WIDTH = 300f;
    private static final float DETAIL_HEIGHT = 360f;
    private static final Color POSITIVE = Color.valueOf("7fd37f");
    private static final Color NEGATIVE = Color.valueOf("ff6655");
    private static final Color NEUTRAL = Color.lightGray;

    private static final Pattern NUMBER = Pattern.compile("([+-]?[0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern RATE_LABEL = Pattern.compile("^([+-]?[0-9]+(?:\\.[0-9]+)?[A-Za-z]*)\\s*(.*)$");

    private static class Row {
        String key;
        String name;
        TextureRegion icon;
        String value;
        String kind; // rate / count / signed
        boolean iconRight;
        final List<Row> details = new ArrayList<>();
    }

    private static class RowView {
        final Label nameLabel;
        final Label valueLabel;
        RowView(Label nameLabel, Label valueLabel) {
            this.nameLabel = nameLabel;
            this.valueLabel = valueLabel;
        }
    }

    private static class Group {
        String id;
        String title;
        final List<Row> rows = new ArrayList<>();
        final Map<String, Row> byKey = new LinkedHashMap<>();
    }

    void build() {
        if (built) return;
        built = true;
        loadIcons();

        background(Styles.black6);
        // 隐藏时保持 visible 以便 act 继续跑，但必须禁掉触摸，避免透明面板挡住下层 HUD/地图。
        touchable = Touchable.disabled;
        header.background(Styles.black6);
        header.touchable = Touchable.enabled;
        header.addListener(new InputListener() {
            @Override
            public boolean touchDown(InputEvent event, float x, float y, int pointer, KeyCode button) {
                ensureAnchor();
                dragging = true;
                dragStageX = event.stageX;
                dragStageY = event.stageY;
                // 拖动的是右上角锚点；x/y 局部坐标不参与定位。
                dragStartX = panelRight;
                dragStartY = panelTop;
                return true;
            }

            @Override
            public void touchDragged(InputEvent event, float x, float y, int pointer) {
                if (!dragging) return;
                float nx = dragStartX + (event.stageX - dragStageX);
                float ny = dragStartY + (event.stageY - dragStageY);
                panelRight = clampRight(nx);
                panelTop = clampTop(ny);
                setPosition(panelRight - getWidth(), panelTop - getHeight());
            }

            @Override
            public void touchUp(InputEvent event, float x, float y, int pointer, KeyCode button) {
                if (!dragging) return;
                dragging = false;
                applyPosition();
                Prefs.settings.put("balance-right", panelRight);
                Prefs.settings.put("balance-top", panelTop);
            }
        });

        add(header).growX().row();
        contentCell = add(content).growX().maxHeight(maxHeight()).maxWidth(maxWidth());
        Core.scene.add(this);
    }

    private void loadIcons() {
        for (Item item : Vars.content.items()) {
            if (item.uiIcon != null) {
                iconNames.put(item.uiIcon, item.localizedName);
                iconKinds.put(item.uiIcon, "items");
            }
        }
        for (Liquid liquid : Vars.content.liquids()) {
            if (liquid.uiIcon != null) {
                iconNames.put(liquid.uiIcon, liquid.localizedName);
                iconKinds.put(liquid.uiIcon, "liquids");
            }
        }
        for (Block block : Vars.content.blocks()) {
            if (block.uiIcon != null) {
                iconNames.put(block.uiIcon, block.localizedName);
                iconKinds.put(block.uiIcon, "blocks");
            }
        }
        for (UnitType unit : Vars.content.units()) {
            if (unit.uiIcon != null) {
                iconNames.put(unit.uiIcon, unit.localizedName);
                iconKinds.put(unit.uiIcon, "units");
            }
        }
    }

    /** 由 IndustryCalculator 在选中建筑/建造规划变化时调用；不持续轮询。 */
    public void requestRefresh() {
        pendingRefresh = true;
    }

    @Override
    public void act(float delta) {
        super.act(delta);
        if (!shouldShow()) {
            touchable = Touchable.disabled;
            wasVisible = false;
            return;
        }
        touchable = Touchable.childrenOnly;
        if (!built) build();
        if (!wasVisible) {
            wasVisible = true;
            pendingRefresh = true;
        }
        // 只在切换分组/结构变化时重建；平时只刷新标签文字，不重建控件；不再定时轮询。
        if (pendingRebuild || lastSignature == null) {
            pendingRebuild = false;
            refresh(true);
        } else if (pendingRefresh && !Core.input.isTouched()) {
            pendingRefresh = false;
            refresh(false);
        }
        if (!dragging) applyPosition();
    }

    @Override
    public void draw() {
        if (!shouldShow()) {
            touchable = Touchable.disabled;
            return;
        }
        super.draw();
    }

    private boolean shouldShow() {
        if (!Prefs.settings.bool("selection-calculations")) return false;
        if (element == null || element.isEmpty()) return false;
        if (Vars.state.isMenu()) return false;
        if (Vars.ui.schematics.isShown()) return false;
        if (Vars.ui.content.isShown()) return false;
        if (Vars.ui.database.isShown()) return false;
        if (!Vars.ui.hudfrag.shown) return false;
        return true;
    }

    private void toggleCollapsed() {
        collapsed = !collapsed;
        pendingRebuild = true;
    }

    private void toggleGroup(String id) {
        if (id.equals(activeGroup)) {
            activeGroup = null;
        } else {
            if (activeGroup == null) expandMode = chooseDirection();
            activeGroup = id;
        }
        pendingRebuild = true;
    }

    /** 离哪条边最近就朝哪边展开；角上优先左右展开。 */
    private String chooseDirection() {
        ensureAnchor();
        float sw = Core.scene.getWidth();
        float sh = Core.scene.getHeight();
        float w = getWidth() > 0 ? getWidth() : getPrefWidth();
        float h = getHeight() > 0 ? getHeight() : getPrefHeight();
        float left = panelRight - w;
        float right = sw - panelRight;
        float top = sh - panelTop;
        float bottom = panelTop - h;

        if (Math.min(left, right) <= Math.min(top, bottom)) {
            return left < right ? "right" : "left";
        }
        return bottom < top ? "up" : "down";
    }

    private Group findActive(List<Group> groups) {
        if (activeGroup == null) return null;
        for (Group group : groups) {
            if (group.id.equals(activeGroup)) return group;
        }
        activeGroup = null;
        return null;
    }

    private String signature(List<Group> groups, Group active) {
        // 只看结构：分组/行数/明细数 + 图标身份；不使用名称文本（回退名称可能带会变的数值）。
        StringBuilder sb = new StringBuilder(title).append('|').append(active == null ? "" : active.id);
        for (Group group : groups) {
            sb.append('|').append(group.id).append(':').append(group.rows.size());
        }
        if (active != null) {
            for (Row row : active.rows) {
                sb.append('|').append(System.identityHashCode(row.icon)).append(':').append(row.details.size());
                for (Row detail : row.details) sb.append(':').append(System.identityHashCode(detail.icon));
            }
        }
        return sb.toString();
    }

    private void refresh(boolean force) {
        List<Group> groups = parseGroups();
        Group active = findActive(groups);
        String sig = signature(groups, active);
        if (force || !sig.equals(lastSignature)) {
            lastSignature = sig;
            rebuild(groups, active);
        } else if (active != null) {
            updateRowLabels(active);
        }
    }

    private void updateRowLabels(Group active) {
        List<Row> fresh = new ArrayList<>();
        for (Row row : active.rows) {
            fresh.add(row);
            fresh.addAll(row.details);
        }
        if (fresh.size() != rowViews.size()) {
            lastSignature = null;
            return;
        }
        for (int i = 0; i < fresh.size(); i++) {
            Row row = fresh.get(i);
            RowView view = rowViews.get(i);
            view.nameLabel.setText(row.name == null ? "" : row.name);
            view.valueLabel.setText(row.value == null ? "" : row.value);
            view.valueLabel.setColor(valueColor(row));
        }
    }

    private void rebuild(List<Group> groups, Group active) {
        ensureAnchor();
        float oldScrollY = detailScroll != null ? detailScroll.getScrollY() : 0f;
        String previousActive = lastActiveGroup;
        detailScroll = null;
        float oldLeft = panelRight - getWidth();
        float oldRight = panelRight;
        float oldTop = panelTop;
        float oldBottom = panelTop - getHeight();

        header.clearChildren();
        String headerTitle = title.isEmpty() ? Bungle.calculator("header.plans") : title;
        header.add(new Label(headerTitle, Styles.defaultLabel)).left().growX().pad(6f).color(Pal.accent);
        header.button(collapsed ? Icon.down : Icon.up, Styles.flati, 36f, this::toggleCollapsed)
                .size(36f).padRight(4f);
        header.image(Icon.moveSmall).size(18f).padRight(6f);

        Table groupList = new Table();
        groupList.top().left();
        for (Group group : groups) {
            if (group.rows.isEmpty()) continue;
            boolean open = group.id.equals(activeGroup);
            groupList.button(group.title + " (" + group.rows.size() + ")",
                    open ? Icon.upOpen : Icon.downOpen, Styles.flatt, 44f,
                    () -> toggleGroup(group.id)).growX().left();
            groupList.row();
        }

        Table detailTable = new Table();
        detailTable.top().left();
        if (active != null) {
            for (Row row : active.rows) {
                addRow(detailTable, row, 0);
                for (Row detail : row.details) addRow(detailTable, detail, 1);
            }
        }

        content.clearChildren();
        rowViews.clear();
        content.visible = !collapsed;
        if (collapsed) {
            // 收起时只保留标题栏，内容清空，面板高度由 pack() 收紧。
        } else if (active == null) {
            content.add(groupList).top().left();
        } else if ("left".equals(expandMode) || "right".equals(expandMode)) {
            detailScroll = makeDetailScroll(detailTable);
            if ("left".equals(expandMode)) {
                content.add(detailScroll).top().left().width(DETAIL_WIDTH).height(DETAIL_HEIGHT).padRight(6f);
                content.add(groupList).top().left();
            } else {
                content.add(groupList).top().left();
                content.add(detailScroll).top().left().width(DETAIL_WIDTH).height(DETAIL_HEIGHT).padLeft(6f);
            }
        } else {
            detailScroll = makeDetailScroll(detailTable);
            if ("down".equals(expandMode)) {
                content.add(groupList).top().left();
                content.row();
                content.add(detailScroll).top().left().width(DETAIL_WIDTH).height(DETAIL_HEIGHT);
            } else {
                content.add(detailScroll).top().left().width(DETAIL_WIDTH).height(DETAIL_HEIGHT);
                content.row();
                content.add(groupList).top().left();
            }
        }

        contentCell.maxHeight(collapsed ? 0f : maxHeight()).maxWidth(maxWidth());
        pack();

        // 保持展开方向对应的边缘不动：左右展开保左/右，上下展开保上/下。
        if ("left".equals(expandMode)) {
            panelRight = oldRight;
        } else if ("right".equals(expandMode)) {
            panelRight = oldLeft + getWidth();
        } else if ("down".equals(expandMode)) {
            panelTop = oldTop;
        } else if ("up".equals(expandMode)) {
            panelTop = oldBottom + getHeight();
        }

        if (!dragging) applyPosition();
        if (detailScroll != null && activeGroup != null && activeGroup.equals(previousActive)) {
            detailScroll.layout();
            detailScroll.setScrollY(oldScrollY);
        }
        lastActiveGroup = activeGroup;
        invalidateHierarchy();
    }

    private ScrollPane makeDetailScroll(Table table) {
        ScrollPane scroll = new ScrollPane(table, Styles.smallPane);
        scroll.setScrollingDisabled(true, false);
        scroll.setFadeScrollBars(false);
        scroll.setOverscroll(false, false);
        return scroll;
    }

    private void addRow(Table target, Row row, int depth) {
        Table line = new Table();
        line.left();
        if (row.icon != null && !row.iconRight) {
            line.image(row.icon).size(24f).padRight(6f);
        }
        Label name = new Label(row.name == null ? "" : row.name, Styles.defaultLabel);
        name.setEllipsis(true);
        line.add(name).growX().left().padRight(8f);

        Label value = new Label(row.value == null ? "" : row.value, Styles.defaultLabel);
        value.setAlignment(Align.right);
        value.setColor(valueColor(row));
        line.add(value).right().minWidth(92f);
        if (row.icon != null && row.iconRight) {
            line.image(row.icon).size(24f).padLeft(6f);
        }
        rowViews.add(new RowView(name, value));

        target.add(line).growX()
                .padLeft(depth == 0 ? 6f : 24f)
                .padTop(2f).padBottom(2f);
        target.row();
    }

    private Color valueColor(Row row) {
        if (row.value == null) return NEUTRAL;
        if (row.value.startsWith("-")) return NEGATIVE;
        if (row.value.startsWith("+")) return POSITIVE;
        return NEUTRAL;
    }

    private float maxHeight() {
        return Math.max(90f, Core.scene.getHeight() * 0.55f);
    }

    private float maxWidth() {
        float ratio = activeGroup == null ? 0.45f : 0.9f;
        float cap = activeGroup == null ? 460f : 1000f;
        return Math.max(240f, Math.min(cap, Core.scene.getWidth() * ratio));
    }

    private void ensureAnchor() {
        if (Float.isNaN(panelRight) || Float.isNaN(panelTop)) {
            panelRight = Prefs.settings.real("balance-right", Float.NaN);
            panelTop = Prefs.settings.real("balance-top", Float.NaN);
        }
        if (Float.isNaN(panelRight) || Float.isNaN(panelTop)) {
            panelRight = Core.scene.getWidth() - 8f;
            panelTop = Core.scene.getHeight() - 8f;
        }
    }

    private void applyPosition() {
        ensureAnchor();
        panelRight = clampRight(panelRight);
        panelTop = clampTop(panelTop);
        snapToEdges();
        panelRight = clampRight(panelRight);
        panelTop = clampTop(panelTop);
        setPosition(panelRight - getWidth(), panelTop - getHeight());
    }

    /** 靠近屏幕上下左右边时自动吸附；只移动，不改宽高。 */
    private void snapToEdges() {
        float sw = Core.scene.getWidth();
        float sh = Core.scene.getHeight();
        float w = getWidth();
        float h = getHeight();
        float left = panelRight - w;
        float bottom = panelTop - h;

        if (Math.abs(panelRight - sw) <= SNAP_DISTANCE || Math.abs(left) <= SNAP_DISTANCE) {
            panelRight = (panelRight - w / 2f >= sw / 2f) ? sw : w;
        }
        if (Math.abs(panelTop - sh) <= SNAP_DISTANCE || Math.abs(bottom) <= SNAP_DISTANCE) {
            panelTop = (panelTop - h / 2f >= sh / 2f) ? sh : h;
        }
    }

    private float clampRight(float right) {
        float min = Math.min(getWidth(), Core.scene.getWidth());
        return Mathf.clamp(right, min, Core.scene.getWidth());
    }

    private float clampTop(float top) {
        float min = Math.min(getHeight(), Core.scene.getHeight());
        return Mathf.clamp(top, min, Core.scene.getHeight());
    }

    private List<Group> parseGroups() {
        Map<String, Group> map = new LinkedHashMap<>();
        title = "";

        String perSec = Bungle.core("unit.persecond");
        Group lastGroup = null;
        Row lastRow = null;

        for (int i = 0; i < element.size(); i++) {
            OverlayLine line = element.lines.get(i);
            if (line == null) continue;

            boolean detail = line.before != null && line.before.startsWith("[lightgray]>");
            if (detail) {
                if (lastGroup == null || lastRow == null) continue;
                String name = iconName(line.firstContent);
                String value = clean(line.firstString);
                if (name == null || name.isEmpty()) name = clean(line.firstString);
                Row row = new Row();
                row.key = name;
                row.name = name;
                row.icon = line.firstContent;
                row.value = value;
                row.kind = "count";
                addDetail(lastRow, row);
                continue;
            }

            if (line.before == null && line.firstContent == null && line.firstString != null) {
                if (title.isEmpty()) title = clean(line.firstString);
                continue;
            }

            String groupId;
            String name;
            String value;
            String kind = "rate";

            if (line.firstContent == Icon.power.getRegion()) {
                groupId = "power";
                name = Bungle.calculator("group.power");
                value = clean(line.firstString);
            } else if (line.firstContent == Icon.modeAttack.getRegion()
                    || (line.firstString != null && (line.firstString.contains(Bungle.calculator("line.air-dps"))
                    || line.firstString.contains(Bungle.calculator("line.ground-dps"))))) {
                groupId = "combat";
                String raw = clean(line.firstString);
                Matcher m = RATE_LABEL.matcher(raw);
                if (m.matches()) {
                    value = m.group(1);
                    name = m.group(2).isEmpty() ? Bungle.calculator("group.combat") : m.group(2);
                } else {
                    value = raw;
                    name = Bungle.calculator("group.combat");
                }
            } else if (line.before != null && (line.before.indexOf(Iconc.waves) >= 0
                    || (line.firstContent == null && line.firstString == null))) {
                groupId = "heat";
                name = Bungle.calculator("group.heat");
                value = extractNumber(clean(line.before), perSec);
            } else {
                String iconKind = iconKinds.get(line.firstContent);
                name = iconName(line.firstContent);
                value = clean(line.firstString);

                // 先按数值格式区分建筑数量和建造需求，避免物品/方块图标碰撞导致误判。
                String rawFirst = line.firstString == null ? "" : line.firstString;
                boolean requirementLine = rawFirst.matches(".*\\[(red|green)\\][+-][0-9]+$");
                boolean buildingLine = rawFirst.matches(".*\\[white\\]x[0-9]+(?:\\.[0-9]+)?$");

                if (requirementLine) {
                    groupId = "requirements";
                    kind = "signed";
                } else if (buildingLine) {
                    groupId = "buildings";
                    kind = "count";
                } else if (iconKind == null) {
                    groupId = "other";
                    if (name == null || name.isEmpty()) name = clean(line.firstString);
                } else if (iconKind.equals("liquids")) {
                    groupId = "liquids";
                } else if (iconKind.equals("units")) {
                    groupId = "payload";
                } else if (iconKind.equals("blocks")) {
                    groupId = "buildings";
                    kind = "count";
                } else {
                    boolean hasRate = line.firstString != null && line.firstString.contains(perSec);
                    groupId = hasRate ? "items" : "requirements";
                    if (!hasRate) kind = "signed";
                }
            }

            if (name == null || name.isEmpty()) name = Bungle.calculator("group." + groupId);
            if (value == null) value = "";
            if ("other".equals(groupId) && name.equals(Bungle.calculator("group.other")) && value.isEmpty()) continue;

            Group group = map.computeIfAbsent(groupId, id -> {
                Group g = new Group();
                g.id = id;
                g.title = Bungle.calculator("group." + id);
                return g;
            });
            Row row = new Row();
            row.key = name;
            row.name = name;
            row.icon = line.firstContent;
            row.value = value;
            row.kind = kind;
            row.iconRight = "combat".equals(groupId);
            addRow(group, row);
            lastGroup = group;
            lastRow = row;
        }

        List<Group> ordered = new ArrayList<>();
        String[] order = {"items", "liquids", "payload", "power", "heat", "combat", "buildings", "requirements", "other"};
        for (String id : order) {
            Group g = map.get(id);
            if (g != null) ordered.add(g);
        }
        for (Group g : map.values()) {
            if (!ordered.contains(g)) ordered.add(g);
        }
        return ordered;
    }

    private void addRow(Group group, Row row) {
        // 只按类别归组；每个条目保留自己的数值，不做相加合并。
        group.rows.add(row);
    }

    private void addDetail(Row parent, Row row) {
        parent.details.add(row);
    }

    private String extractNumber(String s, String suffix) {
        if (s == null) return "";
        Matcher m = NUMBER.matcher(s);
        if (m.find()) return m.group(1) + suffix;
        return s;
    }

    private String iconName(TextureRegion icon) {
        if (icon == null) return null;
        return iconNames.get(icon);
    }

    private String clean(String s) {
        if (s == null) return "";
        s = Strings.stripColors(s);
        s = s.replace(String.valueOf(Iconc.waves), "");
        return s.replaceAll("\\s+", " ").trim();
    }
}
