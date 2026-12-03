package com.example.social.client.graph;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Розкладка графа підписок «острівцями»: кожна спільнота — окремий круглий кластер.
 *
 * <p>Рахується у два кроки.
 * <ol>
 *   <li>Спільноти як цілі кружки. Розмір кружка залежить від кількості учасників. Кружки
 *       тягнуться до тих спільнот, на які їхні учасники найчастіше підписані, і не накладаються
 *       один на одного: між ними завжди лишається проміжок.</li>
 *   <li>Вузли всередині кожної спільноти (Fruchterman–Reingold лише на внутрішніх ребрах).
 *       Учасники, підписані на інші спільноти, зсуваються до того боку кружка, де ті спільноти.</li>
 * </ol>
 * Вузли без спільноти й спільноти з одного учасника стають маленькими окремими кружками
 * і лягають поруч зі спільнотою, з якою найбільше пов'язані.
 *
 * <p>Без JavaFX — чиста математика, рахується у фоновому потоці.
 */
public final class ForceLayout {

    /** Розмір «світу», у якому рахуються координати; на екрані масштабуються під полотно. */
    public static final double SIZE = 1000.0;

    /** Радіус кружка спільноти = RADIUS · √(учасників); відстань між сусідніми вузлами ≈ 1. */
    private static final double RADIUS = 0.62;
    /** Проміжок між кружками спільнот: стала частина + частка від їхніх радіусів. */
    private static final double GAP = 1.2;
    private static final double GAP_SHARE = 0.3;
    /** Тяжіння спільноти до пов'язаних з нею спільнот. */
    private static final double LINK_PULL = 0.08;
    /** Тяжіння всіх кружків до центру, щоб картинка була компактною. */
    private static final double GRAVITY = 0.02;
    /** Тяжіння вузла всередині кружка до його центру (робить кружок круглим). */
    private static final double LOCAL_GRAVITY = 0.12;
    /** Наскільки вузли з підписками на інші спільноти зсуваються до них. */
    private static final double BRIDGE_PULL = 1.6;

    private ForceLayout() {
    }

    /**
     * @param nodeCount  кількість вузлів (індекси 0..n-1)
     * @param edges      ребра як пари індексів [from, to]; напрям для розкладки не важливий
     * @param groups     номер групи (спільноти) кожного вузла, -1 — без спільноти
     * @param iterations кількість ітерацій (300–500 достатньо для сотень вузлів)
     * @param seed       зерно випадковості: однакове зерно — однакова картинка
     * @return координати [x, y] кожного вузла в межах 0..SIZE
     */
    public static double[][] compute(int nodeCount, int[][] edges, int[] groups, int iterations, long seed) {
        return compute(nodeCount, edges, groups, iterations, seed, 1.0);
    }

    /**
     * Те саме, але спільноти розкладаються під форму полотна: на широкому полотні вони
     * розходяться вшир, а не збираються квадратом посередині.
     *
     * @param aspect ширина полотна, поділена на висоту (обмежується до 0.5..3)
     */
    public static double[][] compute(int nodeCount, int[][] edges, int[] groups, int iterations, long seed,
                                     double aspect) {
        double[][] pos = new double[nodeCount][2];
        if (nodeCount == 0) {
            return pos;
        }
        Random random = new Random(seed);

        int[] cluster = clusters(nodeCount, groups);
        int clusterCount = Arrays.stream(cluster).max().orElse(0) + 1;
        int[][] members = membersOf(cluster, clusterCount);
        double[] radius = new double[clusterCount];
        for (int c = 0; c < clusterCount; c++) {
            radius[c] = RADIUS * Math.sqrt(members[c].length);
        }

        double stretch = Double.isFinite(aspect) ? Math.clamp(aspect, 0.5, 3.0) : 1.0;
        double[][] anchor = placeClusters(edges, cluster, radius, iterations, random, stretch);
        double[][] local = placeInsideClusters(nodeCount, edges, cluster, members, radius, anchor, iterations, random);

        for (int i = 0; i < nodeCount; i++) {
            pos[i][0] = anchor[cluster[i]][0] + local[i][0];
            pos[i][1] = anchor[cluster[i]][1] + local[i][1];
        }
        fitToSize(pos);
        return pos;
    }

    // ===== Кластери =====

    /**
     * Номер кружка для кожного вузла. Спільноти з кількох учасників ідуть першими (у порядку
     * номерів груп), далі — по кружку на кожен вузол без спільноти чи з однолюдної спільноти.
     * Якщо спільнот немає зовсім, усі вузли — один кружок (звичайна силова розкладка).
     */
    private static int[] clusters(int nodeCount, int[] groups) {
        Map<Integer, Integer> groupSize = new HashMap<>();
        for (int g : groups) {
            if (g >= 0) {
                groupSize.merge(g, 1, Integer::sum);
            }
        }
        int[] cluster = new int[nodeCount];
        if (groupSize.values().stream().noneMatch(s -> s > 1)) {
            return cluster;   // усі в кластері 0
        }
        Map<Integer, Integer> clusterOfGroup = new HashMap<>();
        groupSize.keySet().stream().sorted()
                .filter(g -> groupSize.get(g) > 1)
                .forEach(g -> clusterOfGroup.put(g, clusterOfGroup.size()));
        int next = clusterOfGroup.size();
        for (int i = 0; i < nodeCount; i++) {
            Integer c = groups[i] >= 0 ? clusterOfGroup.get(groups[i]) : null;
            cluster[i] = c != null ? c : next++;
        }
        return cluster;
    }

    private static int[][] membersOf(int[] cluster, int clusterCount) {
        int[] size = new int[clusterCount];
        for (int c : cluster) {
            size[c]++;
        }
        int[][] members = new int[clusterCount][];
        for (int c = 0; c < clusterCount; c++) {
            members[c] = new int[size[c]];
        }
        int[] filled = new int[clusterCount];
        for (int i = 0; i < cluster.length; i++) {
            members[cluster[i]][filled[cluster[i]]++] = i;
        }
        return members;
    }

    // ===== Крок 1: кружки спільнот =====

    private static double[][] placeClusters(int[][] edges, int[] cluster, double[] radius,
                                            int iterations, Random random, double aspect) {
        int count = radius.length;
        double[][] p = new double[count][2];
        if (count == 1) {
            return p;
        }

        // Скільки підписок між кожною парою кружків і скільки зовнішніх підписок у кожного
        Map<Long, Integer> links = new HashMap<>();
        int[] external = new int[count];
        for (int[] e : edges) {
            int a = cluster[e[0]];
            int b = cluster[e[1]];
            if (a != b) {
                links.merge(key(Math.min(a, b), Math.max(a, b), count), 1, Integer::sum);
                external[a]++;
                external[b]++;
            }
        }
        List<int[]> pairs = new ArrayList<>();
        for (Map.Entry<Long, Integer> entry : links.entrySet()) {
            long k = entry.getKey();
            pairs.add(new int[]{(int) (k / count), (int) (k % count), entry.getValue()});
        }
        pairs.sort((x, y) -> x[0] != y[0] ? Integer.compare(x[0], y[0]) : Integer.compare(x[1], y[1]));

        // Початок: кружки по колу, площа кола — із запасом на всі кружки
        double area = 0;
        for (double r : radius) {
            area += (r + GAP) * (r + GAP);
        }
        double ring = Math.sqrt(area) * 1.2;
        for (int c = 0; c < count; c++) {
            double angle = 2 * Math.PI * c / count + random.nextDouble() * 0.5;
            double r = ring * (0.6 + 0.4 * random.nextDouble());
            p[c][0] = r * Math.cos(angle) * Math.sqrt(aspect);
            p[c][1] = r * Math.sin(angle) / Math.sqrt(aspect);
        }

        // По горизонталі всі тяжіння слабші в aspect² разів — купка кружків витягується під полотно
        double squeeze = aspect * aspect;
        double[][] move = new double[count][2];
        double step = ring * 0.1;
        for (int iter = 0; iter < iterations; iter++) {
            for (double[] m : move) {
                m[0] = 0;
                m[1] = 0;
            }
            // кожен кружок тягнеться до «своїх» спільнот пропорційно частці підписок на них
            for (int[] pair : pairs) {
                int a = pair[0];
                int b = pair[1];
                double dx = p[b][0] - p[a][0];
                double dy = p[b][1] - p[a][1];
                double toA = LINK_PULL * pair[2] / external[a];
                double toB = LINK_PULL * pair[2] / external[b];
                move[a][0] += dx * toA / squeeze;
                move[a][1] += dy * toA;
                move[b][0] -= dx * toB / squeeze;
                move[b][1] -= dy * toB;
            }
            for (int c = 0; c < count; c++) {
                move[c][0] -= p[c][0] * GRAVITY / squeeze;
                move[c][1] -= p[c][1] * GRAVITY;
                double len = Math.hypot(move[c][0], move[c][1]);
                if (len > step) {
                    move[c][0] *= step / len;
                    move[c][1] *= step / len;
                }
                p[c][0] += move[c][0];
                p[c][1] += move[c][1];
            }
            separate(p, radius, random);
            step = Math.max(step * 0.98, 0.01);
        }
        for (int pass = 0; pass < 50; pass++) {
            if (!separate(p, radius, random)) {
                break;
            }
        }
        return p;
    }

    /**
     * Розсуває кружки, що накладаються (з урахуванням проміжку). Менший кружок зсувається
     * більше, ніж великий. Повертає true, якщо щось довелося розсунути.
     */
    private static boolean separate(double[][] p, double[] radius, Random random) {
        boolean moved = false;
        for (int a = 0; a < p.length; a++) {
            for (int b = a + 1; b < p.length; b++) {
                double need = radius[a] + radius[b] + GAP + GAP_SHARE * (radius[a] + radius[b]);
                double dx = p[b][0] - p[a][0];
                double dy = p[b][1] - p[a][1];
                double dist = Math.hypot(dx, dy);
                if (dist >= need) {
                    continue;
                }
                double overlap = need - dist;
                if (dist < 1e-9) {   // центри збіглися — розсунути у випадковому напрямку
                    double angle = random.nextDouble() * 2 * Math.PI;
                    dx = Math.cos(angle);
                    dy = Math.sin(angle);
                    dist = 1;
                }
                double wa = radius[b] * radius[b];
                double wb = radius[a] * radius[a];
                double share = overlap / (wa + wb);
                p[a][0] -= dx / dist * share * wa;
                p[a][1] -= dy / dist * share * wa;
                p[b][0] += dx / dist * share * wb;
                p[b][1] += dy / dist * share * wb;
                moved = true;
            }
        }
        return moved;
    }

    private static long key(int a, int b, int count) {
        return (long) a * count + b;
    }

    // ===== Крок 2: вузли всередині кружків =====

    private static double[][] placeInsideClusters(int nodeCount, int[][] edges, int[] cluster, int[][] members,
                                                  double[] radius, double[][] anchor, int iterations, Random random) {
        double[][] local = new double[nodeCount][2];

        // Внутрішні ребра кожного кружка і «куди тягне» кожен вузол через зовнішні підписки
        List<List<int[]>> inner = new ArrayList<>();
        for (int c = 0; c < members.length; c++) {
            inner.add(new ArrayList<>());
        }
        double[][] bridge = new double[nodeCount][2];
        int[] degree = new int[nodeCount];
        for (int[] e : edges) {
            int a = e[0];
            int b = e[1];
            degree[a]++;
            degree[b]++;
            if (cluster[a] == cluster[b]) {
                inner.get(cluster[a]).add(e);
            } else {
                addDirection(bridge[a], anchor[cluster[a]], anchor[cluster[b]]);
                addDirection(bridge[b], anchor[cluster[b]], anchor[cluster[a]]);
            }
        }
        for (int i = 0; i < nodeCount; i++) {
            if (degree[i] > 0) {
                bridge[i][0] /= degree[i];   // частка зовнішніх підписок: 0 — лише свої, 1 — лише чужі
                bridge[i][1] /= degree[i];
            }
        }

        for (int c = 0; c < members.length; c++) {
            layoutCluster(members[c], inner.get(c), radius[c], bridge, local, iterations, random);
        }
        return local;
    }

    private static void addDirection(double[] sum, double[] from, double[] to) {
        double dx = to[0] - from[0];
        double dy = to[1] - from[1];
        double len = Math.hypot(dx, dy);
        if (len > 1e-9) {
            sum[0] += dx / len;
            sum[1] += dy / len;
        }
    }

    /** Fruchterman–Reingold усередині одного кружка; результат вписується в його радіус. */
    private static void layoutCluster(int[] nodes, List<int[]> edges, double radius, double[][] bridge,
                                      double[][] local, int iterations, Random random) {
        int n = nodes.length;
        if (n == 1) {
            return;   // один вузол — у центрі свого кружка
        }
        Map<Integer, Integer> indexOf = new HashMap<>();
        for (int i = 0; i < n; i++) {
            indexOf.put(nodes[i], i);
        }
        double[][] p = new double[n][2];
        for (int i = 0; i < n; i++) {
            double angle = random.nextDouble() * 2 * Math.PI;
            double r = radius * Math.sqrt(random.nextDouble());
            p[i][0] = r * Math.cos(angle);
            p[i][1] = r * Math.sin(angle);
        }

        double k = 1.0;                       // бажана відстань між вузлами
        double temperature = Math.max(radius * 0.3, 0.5);
        double[][] disp = new double[n][2];
        for (int iter = 0; iter < iterations; iter++) {
            for (double[] d : disp) {
                d[0] = 0;
                d[1] = 0;
            }
            for (int i = 0; i < n; i++) {
                for (int j = i + 1; j < n; j++) {
                    double dx = p[i][0] - p[j][0];
                    double dy = p[i][1] - p[j][1];
                    double dist = Math.max(Math.hypot(dx, dy), 0.01);
                    double force = k * k / dist;
                    disp[i][0] += dx / dist * force;
                    disp[i][1] += dy / dist * force;
                    disp[j][0] -= dx / dist * force;
                    disp[j][1] -= dy / dist * force;
                }
            }
            for (int[] e : edges) {
                int a = indexOf.get(e[0]);
                int b = indexOf.get(e[1]);
                double dx = p[a][0] - p[b][0];
                double dy = p[a][1] - p[b][1];
                double dist = Math.max(Math.hypot(dx, dy), 0.01);
                double force = dist * dist / k / Math.max(1, Math.sqrt(n));
                disp[a][0] -= dx / dist * force;
                disp[a][1] -= dy / dist * force;
                disp[b][0] += dx / dist * force;
                disp[b][1] += dy / dist * force;
            }
            for (int i = 0; i < n; i++) {
                double[] pull = bridge[nodes[i]];
                disp[i][0] += pull[0] * BRIDGE_PULL * radius - p[i][0] * LOCAL_GRAVITY * Math.sqrt(n);
                disp[i][1] += pull[1] * BRIDGE_PULL * radius - p[i][1] * LOCAL_GRAVITY * Math.sqrt(n);
                double len = Math.max(Math.hypot(disp[i][0], disp[i][1]), 0.01);
                double step = Math.min(len, temperature);
                p[i][0] += disp[i][0] / len * step;
                p[i][1] += disp[i][1] / len * step;
            }
            temperature = Math.max(temperature * 0.97, 0.005);
        }

        // Центрувати і вписати в радіус кружка; рідкісні «викиди» притискаються до краю
        double cx = 0;
        double cy = 0;
        for (double[] q : p) {
            cx += q[0];
            cy += q[1];
        }
        cx /= n;
        cy /= n;
        double[] dist = new double[n];
        for (int i = 0; i < n; i++) {
            p[i][0] -= cx;
            p[i][1] -= cy;
            dist[i] = Math.hypot(p[i][0], p[i][1]);
        }
        double[] sorted = dist.clone();
        Arrays.sort(sorted);
        double reach = Math.max(sorted[(int) Math.floor((n - 1) * 0.95)], 1e-6);
        double scale = radius / reach;
        for (int i = 0; i < n; i++) {
            double f = scale;
            if (dist[i] * scale > radius) {
                f = radius / dist[i];
            }
            local[nodes[i]][0] = p[i][0] * f;
            local[nodes[i]][1] = p[i][1] * f;
        }
    }

    /** Масштабує координати так, щоб граф займав 0..SIZE з невеликим відступом. */
    private static void fitToSize(double[][] pos) {
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (double[] p : pos) {
            minX = Math.min(minX, p[0]);
            minY = Math.min(minY, p[1]);
            maxX = Math.max(maxX, p[0]);
            maxY = Math.max(maxY, p[1]);
        }
        double span = Math.max(Math.max(maxX - minX, maxY - minY), 1e-6);
        double margin = SIZE * 0.05;
        double scale = (SIZE - 2 * margin) / span;
        double offsetX = (SIZE - (maxX - minX) * scale) / 2;
        double offsetY = (SIZE - (maxY - minY) * scale) / 2;
        for (double[] p : pos) {
            p[0] = (p[0] - minX) * scale + offsetX;
            p[1] = (p[1] - minY) * scale + offsetY;
        }
    }
}