package dexnote;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

public class Main {
    static final Gson G = new Gson();
    static String url, user, pass;

    static Connection db() throws SQLException {
        return DriverManager.getConnection(url, user, pass);
    }

    public static void main(String[] args) throws Exception {
        // Render entrega DATABASE_URL como postgres://usuario:clave@host:5432/base
        URI u = new URI(System.getenv("DATABASE_URL"));
        String[] ui = u.getUserInfo().split(":", 2);
        user = ui[0];
        pass = ui[1];
        url = "jdbc:postgresql://" + u.getHost() + ":" + (u.getPort() == -1 ? 5432 : u.getPort()) + u.getPath();
        initDb();
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer s = HttpServer.create(new InetSocketAddress(port), 0);
        s.createContext("/", Main::handle);
        s.start();
        System.out.println("Dexnote API en puerto " + port);
    }

    static void initDb() throws SQLException {
        try (Connection c = db(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS atletas(id SERIAL PRIMARY KEY, nombre TEXT NOT NULL, club TEXT, token TEXT UNIQUE NOT NULL);"
                + "CREATE TABLE IF NOT EXISTS sesiones(id SERIAL PRIMARY KEY, atleta_id INT NOT NULL REFERENCES atletas(id),"
                + " ejercicio TEXT NOT NULL, peso NUMERIC(6,2) NOT NULL, series INT NOT NULL, reps INT NOT NULL,"
                + " rpe INT NOT NULL, fecha DATE NOT NULL DEFAULT CURRENT_DATE);"
                + "INSERT INTO atletas(nombre,club,token) VALUES('Atleta Demo','2TGym','demo') ON CONFLICT DO NOTHING;");
        }
    }

    static void handle(HttpExchange x) throws IOException {
        Headers h = x.getResponseHeaders();
        h.add("Access-Control-Allow-Origin", "*");
        h.add("Access-Control-Allow-Headers", "Content-Type");
        h.add("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        h.add("Content-Type", "application/json; charset=utf-8");
        int code = 200;
        String body;
        try {
            String m = x.getRequestMethod(), p = x.getRequestURI().getPath();
            if (m.equals("OPTIONS")) { x.sendResponseHeaders(204, -1); x.close(); return; }
            Map<String, String> q = query(x.getRequestURI().getRawQuery());
            if (p.equals("/health")) body = "{\"ok\":true}";
            else if (p.equals("/api/atleta") && m.equals("GET")) body = G.toJson(atleta(q.get("token")));
            else if (p.equals("/api/sesiones") && m.equals("GET")) body = G.toJson(sesiones(q.get("token")));
            else if (p.equals("/api/sesiones") && m.equals("POST")) body = G.toJson(nuevaSesion(json(x)));
            else if (p.equals("/api/atletas") && m.equals("POST")) body = G.toJson(nuevoAtleta(json(x)));
            else { code = 404; body = "{\"error\":\"Ruta no encontrada\"}"; }
        } catch (IllegalArgumentException | JsonParseException e) {
            code = 400; body = err(e.getMessage());
        } catch (NoSuchElementException e) {
            code = 404; body = err(e.getMessage());
        } catch (Exception e) {
            e.printStackTrace(); code = 500; body = err("Error interno");
        }
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    static String err(String msg) { JsonObject o = new JsonObject(); o.addProperty("error", String.valueOf(msg)); return o.toString(); }

    static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String kv : raw.split("&")) {
            String[] p = kv.split("=", 2);
            m.put(URLDecoder.decode(p[0], StandardCharsets.UTF_8), p.length > 1 ? URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "");
        }
        return m;
    }

    static JsonObject json(HttpExchange x) throws IOException {
        return JsonParser.parseString(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    static String req(JsonObject o, String k) {
        if (!o.has(k) || o.get(k).isJsonNull() || o.get(k).getAsString().isBlank()) throw new IllegalArgumentException("Falta el campo " + k);
        return o.get(k).getAsString().trim();
    }

    static Map<String, Object> atleta(String token) throws SQLException {
        if (token == null) throw new IllegalArgumentException("Falta token");
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement("SELECT nombre, club FROM atletas WHERE token=?")) {
            ps.setString(1, token);
            ResultSet r = ps.executeQuery();
            if (!r.next()) throw new NoSuchElementException("Atleta no encontrado");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("nombre", r.getString(1)); m.put("club", r.getString(2));
            return m;
        }
    }

    static List<Map<String, Object>> sesiones(String token) throws SQLException {
        if (token == null) throw new IllegalArgumentException("Falta token");
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(
            "SELECT s.id, s.ejercicio, s.peso, s.series, s.reps, s.rpe, s.fecha FROM sesiones s "
            + "JOIN atletas a ON a.id=s.atleta_id WHERE a.token=? ORDER BY s.fecha DESC, s.id DESC LIMIT 200")) {
            ps.setString(1, token);
            ResultSet r = ps.executeQuery();
            while (r.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.getInt(1)); m.put("ejercicio", r.getString(2)); m.put("peso", r.getDouble(3));
                m.put("series", r.getInt(4)); m.put("reps", r.getInt(5)); m.put("rpe", r.getInt(6)); m.put("fecha", r.getString(7));
                out.add(m);
            }
        }
        return out;
    }

    static Map<String, Object> nuevaSesion(JsonObject o) throws SQLException {
        String token = req(o, "token"), ej = req(o, "ejercicio");
        double peso = Double.parseDouble(req(o, "peso"));
        int series = Integer.parseInt(req(o, "series")), reps = Integer.parseInt(req(o, "reps")), rpe = Integer.parseInt(req(o, "rpe"));
        if (peso <= 0 || series < 1 || reps < 1 || rpe < 1 || rpe > 10) throw new IllegalArgumentException("Valores fuera de rango (RPE 1-10)");
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(
            "INSERT INTO sesiones(atleta_id,ejercicio,peso,series,reps,rpe) SELECT id,?,?,?,?,? FROM atletas WHERE token=?")) {
            ps.setString(1, ej); ps.setDouble(2, peso); ps.setInt(3, series); ps.setInt(4, reps); ps.setInt(5, rpe); ps.setString(6, token);
            if (ps.executeUpdate() == 0) throw new NoSuchElementException("Atleta no encontrado");
        }
        return Map.of("ok", true);
    }

    static Map<String, Object> nuevoAtleta(JsonObject o) throws SQLException {
        String nombre = req(o, "nombre"), club = o.has("club") ? o.get("club").getAsString() : "";
        String token = UUID.randomUUID().toString().substring(0, 8);
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement("INSERT INTO atletas(nombre,club,token) VALUES(?,?,?)")) {
            ps.setString(1, nombre); ps.setString(2, club); ps.setString(3, token); ps.executeUpdate();
        }
        return Map.of("token", token);
    }
}
