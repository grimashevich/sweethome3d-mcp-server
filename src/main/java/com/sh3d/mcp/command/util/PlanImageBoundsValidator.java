package com.sh3d.mcp.command.util;

import com.eteks.sweethome3d.model.HomeObject;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.Selectable;
import com.eteks.sweethome3d.model.Wall;

import java.util.List;

/** Проверяет рамку объектов до передачи плана в растровый рендерер SH3D. */
public final class PlanImageBoundsValidator {

    private static final int MAX_PLAN_EXTENT_CM = 1_000_000;

    private PlanImageBoundsValidator() {
    }

    /**
     * Возвращает причину отказа или {@code null}, если рамка допустима.
     * Самая далёкая точка выбирается по расстоянию от начала координат;
     * у подписей учитываются также углы оценочного квадрата текста.
     * Если есть опасная стена, рамки всех стен оцениваются по исходным значениям
     * без построения контуров, в том числе контуров соединённых соседей.
     */
    public static String validate(List<Selectable> items) {
        // Проверяем все стены заранее: построение контура может затронуть и соседнюю стену.
        boolean hasDangerousWalls = false;
        for (Selectable item : items) {
            if (item instanceof Wall) {
                WallValidation result = validateWall((Wall) item);
                if (result.refusal != null) {
                    return result.refusal;
                }
                hasDangerousWalls |= result.dangerous;
            }
        }

        Bounds bounds = new Bounds();
        for (Selectable item : items) {
            if (hasDangerousWalls && item instanceof Wall) {
                addWallBounds(bounds, (Wall) item);
                continue;
            }
            for (float[] point : item.getPoints()) {
                if (!Float.isFinite(point[0])) {
                    return nonFinite(item, point[0]);
                }
                if (!Float.isFinite(point[1])) {
                    return nonFinite(item, point[1]);
                }
                bounds.add(item, point[0], point[1]);
            }
            if (item instanceof Label) {
                Label label = (Label) item;
                if (label.getStyle() != null) {
                    float fontSize = label.getStyle().getFontSize();
                    if (!Float.isFinite(fontSize)) {
                        return nonFinite(item, fontSize);
                    }
                    // double не даёт размеру текста переполниться при умножении конечных float.
                    double halfSize = (double) fontSize * Math.max(1, label.getText().length()) / 2;
                    bounds.add(item, label.getX() - halfSize, label.getY() - halfSize);
                    bounds.add(item, label.getX() + halfSize, label.getY() - halfSize);
                    bounds.add(item, label.getX() - halfSize, label.getY() + halfSize);
                    bounds.add(item, label.getX() + halfSize, label.getY() + halfSize);
                }
            }
        }
        return !(bounds.width() <= MAX_PLAN_EXTENT_CM) || !(bounds.height() <= MAX_PLAN_EXTENT_CM)
                ? bounds.tooLarge() : null;
    }

    private static WallValidation validateWall(Wall wall) {
        float[] values = {wall.getXStart(), wall.getYStart(), wall.getXEnd(), wall.getYEnd(),
                wall.getThickness(), wall.getArcExtent() != null ? wall.getArcExtent() : 0};
        boolean dangerous = false;
        for (float value : values) {
            if (!Float.isFinite(value)) {
                return new WallValidation(nonFinite(wall, value), false);
            }
            if (Math.abs((double) value) > MAX_PLAN_EXTENT_CM) {
                dangerous = true;
            }
        }
        return new WallValidation(null, dangerous);
    }

    /**
     * Добавляет консервативную рамку без вызова {@code Wall.getPoints()}.
     * Прямоугольник концов расширяется на половину толщины и стрелку дуги
     * {@code L / 2 * tan(|arcExtent| / 4)}, где L — длина хорды.
     * Для угла меньше полного оборота этот запас покрывает отклонение от хорды,
     * в том числе выход большой дуги за концы. При угле от полного оборота берём
     * диаметр окружности {@code L / |sin(arcExtent / 2)|}, покрывающий всю дугу.
     * Вычисления в double не переполняются на разностях конечных float.
     */
    private static void addWallBounds(Bounds bounds, Wall wall) {
        double padding = Math.abs((double) wall.getThickness()) / 2;
        if (wall.getArcExtent() != null && wall.getArcExtent() != 0) {
            double arc = Math.abs((double) wall.getArcExtent());
            double chord = Math.hypot((double) wall.getXEnd() - wall.getXStart(),
                    (double) wall.getYEnd() - wall.getYStart());
            padding += arc < 2 * Math.PI
                    ? chord / 2 * Math.tan(arc / 4)
                    : chord / Math.abs(Math.sin(arc / 2));
        }
        double minX = Math.min(wall.getXStart(), wall.getXEnd()) - padding;
        double minY = Math.min(wall.getYStart(), wall.getYEnd()) - padding;
        double maxX = Math.max(wall.getXStart(), wall.getXEnd()) + padding;
        double maxY = Math.max(wall.getYStart(), wall.getYEnd()) + padding;
        bounds.add(wall, minX, minY);
        bounds.add(wall, minX, maxY);
        bounds.add(wall, maxX, minY);
        bounds.add(wall, maxX, maxY);
    }

    private static final class WallValidation {
        private final String refusal;
        private final boolean dangerous;

        WallValidation(String refusal, boolean dangerous) {
            this.refusal = refusal;
            this.dangerous = dangerous;
        }
    }

    private static String itemId(Selectable item) {
        return item instanceof HomeObject ? ((HomeObject) item).getId() : item.getClass().getSimpleName();
    }

    private static String nonFinite(Selectable item, float value) {
        return "Plan cannot be exported as an image: " + itemId(item)
                + " has a non-finite coordinate (" + value + "). Delete it or load a corrected file.";
    }

    private static final class Bounds {
        private double minX = Double.POSITIVE_INFINITY;
        private double minY = Double.POSITIVE_INFINITY;
        private double maxX = Double.NEGATIVE_INFINITY;
        private double maxY = Double.NEGATIVE_INFINITY;
        private Selectable farthestItem;
        private double farthestX;
        private double farthestY;
        private double farthestDistanceSquared = -1;

        void add(Selectable item, double x, double y) {
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
            double distanceSquared = x * x + y * y;
            if (distanceSquared > farthestDistanceSquared) {
                farthestDistanceSquared = distanceSquared;
                farthestItem = item;
                farthestX = x;
                farthestY = y;
            }
        }

        double width() {
            return farthestItem == null ? 0 : maxX - minX;
        }

        double height() {
            return farthestItem == null ? 0 : maxY - minY;
        }

        String tooLarge() {
            return "Plan is too large to export as an image: the plan spans " + width() + " x " + height()
                    + " cm, the limit is " + MAX_PLAN_EXTENT_CM + " cm (10 km). The farthest item is "
                    + itemId(farthestItem) + " at (" + farthestX + ", " + farthestY
                    + "). Move or delete it and export again.";
        }
    }
}
