package dexnote;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class Main {
    static final Gson G = new Gson();
    static String url, user, pass;
    static final String[] STD = {"Snatch", "Clean & Jerk", "Back Squat", "Front Squat", "Bench Press"};

    static class Http extends RuntimeException {
        final int code;
        Http(int c, String m) { super(m); code = c; }
    }

    static Connection db() throws SQLException { return DriverManager.getConnection(url, user, pass); }

    // Ejecuta cualquier SQL; si devuelve filas (SELECT / RETURNING) las devuelve como lista de mapas
    static List<Map<String, Object>> rows(String sql, Object... p) throws SQLException {
        try (Connection c = db(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < p.length; i++) ps.setObject(i + 1, p[i]);
            List<Map<String, Object>> out = new ArrayList<>();
            if (!ps.execute()) return out;
            ResultSet r = ps.getResultSet();
            ResultSetMetaData md = r.getMetaData();
            while (r.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    Object v = r.getObject(i);
                    if (v instanceof java.sql.Date || v instanceof Timestamp) v = v.toString();
                    m.put(md.getColumnLabel(i), v);
                }
                out.add(m);
            }
            return out;
        }
    }

    static long id(List<Map<String, Object>> r) { return ((Number) r.get(0).get("id")).longValue(); }

    public static void main(String[] args) throws Exception {
        URI u = new URI(System.getenv("DATABASE_URL"));
        String[] ui = u.getUserInfo().split(":", 2);
        user = ui[0]; pass = ui[1];
        url = "jdbc:postgresql://" + u.getHost() + ":" + (u.getPort() == -1 ? 5432 : u.getPort()) + u.getPath();
        initDb();
        HttpServer s = HttpServer.create(new InetSocketAddress(Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"))), 0);
        s.createContext("/", Main::handle);
        s.start();
        System.out.println("Dexnote API lista");
    }

    static final String[] SEC = {"Potencia", "Pierna", "Empuje", "Elongación", "Entrada en calor"};

    static void initDb() throws Exception {
        try (Connection lock = db()) {
            lock.createStatement().execute("SELECT pg_advisory_lock(7)"); // evita que dos instancias inicialicen a la vez
            rows("CREATE TABLE IF NOT EXISTS usuarios(id SERIAL PRIMARY KEY, usuario TEXT UNIQUE NOT NULL, hash TEXT NOT NULL, salt TEXT NOT NULL,"
                + " nombre TEXT, apellido TEXT, nacimiento DATE);"
                + "CREATE TABLE IF NOT EXISTS tokens(token TEXT PRIMARY KEY, usuario_id INT NOT NULL REFERENCES usuarios(id));"
                + "CREATE TABLE IF NOT EXISTS secciones(id SERIAL PRIMARY KEY, usuario_id INT NOT NULL REFERENCES usuarios(id), nombre TEXT NOT NULL, UNIQUE(usuario_id,nombre));"
                + "CREATE TABLE IF NOT EXISTS ejercicios(id SERIAL PRIMARY KEY, usuario_id INT NOT NULL REFERENCES usuarios(id), nombre TEXT NOT NULL,"
                + " estandar BOOLEAN NOT NULL DEFAULT false, base NUMERIC(6,2) NOT NULL DEFAULT 0);"
                + "ALTER TABLE ejercicios ADD COLUMN IF NOT EXISTS tipo TEXT NOT NULL DEFAULT 'peso';"
                + "ALTER TABLE ejercicios ADD COLUMN IF NOT EXISTS seccion_id INT;"
                + "CREATE TABLE IF NOT EXISTS entrenos(id SERIAL PRIMARY KEY, usuario_id INT NOT NULL REFERENCES usuarios(id), fecha DATE NOT NULL);"
                + "CREATE TABLE IF NOT EXISTS series(id SERIAL PRIMARY KEY, entreno_id INT NOT NULL REFERENCES entrenos(id), ejercicio TEXT NOT NULL,"
                + " planificado NUMERIC(6,2), levantado NUMERIC(6,2) NOT NULL, rpe INT NOT NULL, pr BOOLEAN NOT NULL DEFAULT false);"
                + "ALTER TABLE series ADD COLUMN IF NOT EXISTS nseries INT NOT NULL DEFAULT 1;"
                + "ALTER TABLE series ADD COLUMN IF NOT EXISTS reps INT NOT NULL DEFAULT 1;"
                + "ALTER TABLE series ADD COLUMN IF NOT EXISTS segundos INT NOT NULL DEFAULT 0;"
                + "CREATE TABLE IF NOT EXISTS avances(id SERIAL PRIMARY KEY, usuario_id INT NOT NULL REFERENCES usuarios(id), ejercicio TEXT NOT NULL,"
                + " anterior NUMERIC(6,2), nuevo NUMERIC(6,2) NOT NULL, fecha DATE NOT NULL);");
            String[][] seed = {{"demo", "demo123", "Demo", "Atleta"}, {"franco", "1234", "Franco", "Couturier"},
                               {"mateo", "1234", "Mateo", "Baraldi"}, {"enrique", "1234", "Enrique", "Galvan"}};
            JsonObject b = new JsonObject();
            double[] v = {60, 80, 100, 90, 80};
            for (int i = 0; i < 5; i++) b.addProperty(STD[i], v[i]);
            for (String[] s : seed)
                if (rows("SELECT 1 FROM usuarios WHERE usuario=?", s[0]).isEmpty()) crearUsuario(s[0], s[1], s[2], s[3], "2000-01-01", b);
            for (Map<String, Object> u : rows("SELECT id FROM usuarios")) secciones(((Number) u.get("id")).longValue());
        }
    }

    // Crea las secciones iniciales y asigna los ejercicios estándar (solo si el usuario aún no tiene secciones)
    static void secciones(long uid) throws SQLException {
        if (!rows("SELECT 1 FROM secciones WHERE usuario_id=?", uid).isEmpty()) return;
        for (String s : SEC) rows("INSERT INTO secciones(usuario_id,nombre) VALUES(?,?)", uid, s);
        String[][] map = {{"Snatch", "Potencia"}, {"Clean & Jerk", "Potencia"}, {"Back Squat", "Pierna"}, {"Front Squat", "Pierna"}, {"Bench Press", "Empuje"}};
        for (String[] m : map)
            rows("UPDATE ejercicios SET seccion_id=(SELECT id FROM secciones WHERE usuario_id=? AND nombre=?) WHERE usuario_id=? AND nombre=?", uid, m[1], uid, m[0]);
        String[][] ex = {{"Prensa", "peso", "Pierna"}, {"Plancha", "tiempo", "Entrada en calor"}, {"Pose del niño", "tiempo", "Elongación"}};
        for (String[] e : ex)
            rows("INSERT INTO ejercicios(usuario_id,nombre,estandar,base,tipo,seccion_id) SELECT ?,?,false,0,?,id FROM secciones WHERE usuario_id=? AND nombre=?", uid, e[0], e[1], uid, e[2]);
    }

    static String salt() { byte[] b = new byte[16]; new SecureRandom().nextBytes(b); return Base64.getEncoder().encodeToString(b); }

    static String hash(String clave, String salt) throws Exception {
        byte[] h = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(new PBEKeySpec(clave.toCharArray(), Base64.getDecoder().decode(salt), 65000, 256)).getEncoded();
        return Base64.getEncoder().encodeToString(h);
    }

    static long crearUsuario(String u, String clave, String n, String a, String nac, JsonObject bases) throws Exception {
        if (!rows("SELECT 1 FROM usuarios WHERE usuario=?", u).isEmpty()) throw new Http(409, "Ese usuario ya existe");
        String s = salt();
        long uid = id(rows("INSERT INTO usuarios(usuario,hash,salt,nombre,apellido,nacimiento) VALUES(?,?,?,?,?,?) RETURNING id",
            u, hash(clave, s), s, n, a, nac == null || nac.isBlank() ? null : java.sql.Date.valueOf(nac)));
        for (String e : STD) {
            double b = bases != null && bases.has(e) ? bases.get(e).getAsDouble() : 0;
            if (b < 0) throw new IllegalArgumentException("Marca inválida");
            rows("INSERT INTO ejercicios(usuario_id,nombre,estandar,base) VALUES(?,?,true,?)", uid, e, b);
        }
        secciones(uid);
        return uid;
    }

    static String token(long uid) throws SQLException {
        String t = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        rows("INSERT INTO tokens(token,usuario_id) VALUES(?,?)", t, uid);
        return t;
    }

    static long auth(HttpExchange x) throws SQLException {
        String h = x.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Bearer ")) throw new Http(401, "Sesión requerida");
        List<Map<String, Object>> r = rows("SELECT usuario_id AS id FROM tokens WHERE token=?", h.substring(7));
        if (r.isEmpty()) throw new Http(401, "Sesión inválida");
        return id(r);
    }

    static String req(JsonObject o, String k) {
        if (!o.has(k) || o.get(k).isJsonNull() || o.get(k).getAsString().isBlank()) throw new IllegalArgumentException("Falta el campo " + k);
        return o.get(k).getAsString().trim();
    }

    static void handle(HttpExchange x) throws IOException {
        Headers h = x.getResponseHeaders();
        h.add("Access-Control-Allow-Origin", "*");
        h.add("Access-Control-Allow-Headers", "Content-Type, Authorization");
        h.add("Access-Control-Allow-Methods", "GET,POST,PUT,DELETE,OPTIONS");
        h.add("Content-Type", "application/json; charset=utf-8");
        int code = 200;
        Object out;
        try {
            String m = x.getRequestMethod(), p = x.getRequestURI().getPath();
            if (m.equals("OPTIONS")) { x.sendResponseHeaders(204, -1); x.close(); return; }
            Map<String, String> q = new HashMap<>();
            String raw = x.getRequestURI().getRawQuery();
            if (raw != null) for (String kv : raw.split("&")) { String[] a = kv.split("=", 2); q.put(a[0], a.length > 1 ? URLDecoder.decode(a[1], StandardCharsets.UTF_8) : ""); }
            String txt = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject b = txt.isBlank() ? new JsonObject() : JsonParser.parseString(txt).getAsJsonObject();
            boolean post = m.equals("POST"), get = m.equals("GET"), del = m.equals("DELETE"), put = m.equals("PUT");

            if (p.equals("/health")) out = Map.of("ok", true);
            else if (p.equals("/api/registro") && post) {
                String c = req(b, "clave");
                if (c.length() < 4) throw new IllegalArgumentException("La contraseña debe tener al menos 4 caracteres");
                long uid = crearUsuario(req(b, "usuario").toLowerCase(), c, req(b, "nombre"), req(b, "apellido"),
                    b.has("nacimiento") ? b.get("nacimiento").getAsString() : null, b.has("bases") ? b.getAsJsonObject("bases") : null);
                out = Map.of("token", token(uid));
            } else if (p.equals("/api/login") && post) {
                List<Map<String, Object>> r = rows("SELECT id,hash,salt FROM usuarios WHERE usuario=?", req(b, "usuario").toLowerCase());
                if (r.isEmpty() || !r.get(0).get("hash").equals(hash(req(b, "clave"), (String) r.get(0).get("salt"))))
                    throw new Http(401, "Usuario o contraseña incorrectos");
                out = Map.of("token", token(id(r)));
            } else {
                long uid = auth(x);
                if (p.equals("/api/perfil") && get) {
                    Map<String, Object> u = rows("SELECT nombre,apellido FROM usuarios WHERE id=?", uid).get(0);
                    u.put("ejercicios", rows("SELECT e.id,e.nombre,e.estandar,e.base,e.tipo,e.seccion_id FROM ejercicios e LEFT JOIN secciones s ON s.id=e.seccion_id WHERE e.usuario_id=? ORDER BY s.id NULLS LAST, e.id", uid));
                    u.put("secciones", rows("SELECT id,nombre FROM secciones WHERE usuario_id=? ORDER BY id", uid));
                    out = u;
                } else if (p.equals("/api/historial") && get) {
                    out = rows("SELECT s.id, s.entreno_id, e.fecha, s.ejercicio, s.planificado, s.levantado, s.nseries, s.reps, s.segundos, s.rpe, s.pr FROM series s "
                        + "JOIN entrenos e ON e.id=s.entreno_id WHERE e.usuario_id=? ORDER BY e.fecha DESC, s.entreno_id DESC, s.id", uid);
                } else if (p.equals("/api/avances") && get) {
                    out = rows("SELECT ejercicio,anterior,nuevo,fecha FROM avances WHERE usuario_id=? ORDER BY id DESC", uid);
                } else if (p.equals("/api/sesiones") && post) {
                    JsonArray s = b.getAsJsonArray("series");
                    if (s == null || s.size() == 0) throw new IllegalArgumentException("Sin series");
                    String f = b.has("fecha") ? b.get("fecha").getAsString() : LocalDate.now().toString();
                    long eid = id(rows("INSERT INTO entrenos(usuario_id,fecha) VALUES(?,?) RETURNING id", uid, java.sql.Date.valueOf(f)));
                    for (JsonElement el : s) {
                        JsonObject o = el.getAsJsonObject();
                        String ej = req(o, "ejercicio");
                        double pl = o.get("planificado").getAsDouble(), lev = o.get("levantado").getAsDouble();
                        int rpe = o.get("rpe").getAsInt();
                        int ns = o.has("nseries") ? o.get("nseries").getAsInt() : 1, reps = o.has("reps") ? o.get("reps").getAsInt() : 1;
                        int seg = o.has("segundos") ? o.get("segundos").getAsInt() : 0;
                        double est = o.has("estimado") ? o.get("estimado").getAsDouble() : lev;
                        boolean pr = o.has("pr") && o.get("pr").getAsBoolean();
                        if ((lev <= 0 && seg <= 0) || ns < 1 || reps < 1 || rpe < 1 || rpe > 10) throw new IllegalArgumentException("Valores fuera de rango");
                        rows("INSERT INTO series(entreno_id,ejercicio,planificado,levantado,nseries,reps,segundos,rpe,pr) VALUES(?,?,?,?,?,?,?,?,?)", eid, ej, pl, lev, ns, reps, seg, rpe, pr);
                        if (pr) {
                            List<Map<String, Object>> ant = rows("SELECT base FROM ejercicios WHERE usuario_id=? AND nombre=?", uid, ej);
                            if (!ant.isEmpty()) {
                                rows("INSERT INTO avances(usuario_id,ejercicio,anterior,nuevo,fecha) VALUES(?,?,?,?,?)", uid, ej, ant.get(0).get("base"), est, java.sql.Date.valueOf(f));
                                rows("UPDATE ejercicios SET base=? WHERE usuario_id=? AND nombre=? AND base<?", est, uid, ej, est);
                            }
                        }
                    }
                    out = Map.of("ok", true);
                } else if (p.equals("/api/sesiones") && del) {
                    long sid = Long.parseLong(q.get("id"));
                    rows("DELETE FROM series WHERE entreno_id IN (SELECT id FROM entrenos WHERE id=? AND usuario_id=?)", sid, uid);
                    rows("DELETE FROM entrenos WHERE id=? AND usuario_id=?", sid, uid);
                    out = Map.of("ok", true);
                } else if (p.equals("/api/secciones") && post) {
                    String n = req(b, "nombre");
                    if (!rows("SELECT 1 FROM secciones WHERE usuario_id=? AND lower(nombre)=lower(?)", uid, n).isEmpty()) throw new Http(409, "Esa sección ya existe");
                    out = rows("INSERT INTO secciones(usuario_id,nombre) VALUES(?,?) RETURNING id,nombre", uid, n).get(0);
                } else if (p.equals("/api/secciones") && put) {
                    String n = req(b, "nombre");
                    long sid = Long.parseLong(q.get("id"));
                    if (!rows("SELECT 1 FROM secciones WHERE usuario_id=? AND lower(nombre)=lower(?) AND id<>?", uid, n, sid).isEmpty()) throw new Http(409, "Esa sección ya existe");
                    rows("UPDATE secciones SET nombre=? WHERE id=? AND usuario_id=?", n, sid, uid);
                    out = Map.of("ok", true);
                } else if (p.equals("/api/secciones") && del) {
                    long sid = Long.parseLong(q.get("id"));
                    if (!rows("SELECT 1 FROM ejercicios WHERE seccion_id=? AND usuario_id=?", sid, uid).isEmpty())
                        throw new Http(409, "La sección tiene ejercicios: eliminá esos ejercicios primero");
                    rows("DELETE FROM secciones WHERE id=? AND usuario_id=?", sid, uid);
                    out = Map.of("ok", true);
                } else if (p.equals("/api/ejercicios") && post) {
                    String n = req(b, "nombre");
                    long sid = Long.parseLong(req(b, "seccion_id"));
                    String tipo = b.has("tipo") && b.get("tipo").getAsString().equals("tiempo") ? "tiempo" : "peso";
                    if (rows("SELECT 1 FROM secciones WHERE id=? AND usuario_id=?", sid, uid).isEmpty()) throw new IllegalArgumentException("La sección no existe: creala primero");
                    if (!rows("SELECT 1 FROM ejercicios WHERE usuario_id=? AND lower(nombre)=lower(?)", uid, n).isEmpty()) throw new Http(409, "Ese ejercicio ya existe");
                    double base = tipo.equals("peso") && b.has("base") && !b.get("base").getAsString().isBlank() ? b.get("base").getAsDouble() : 0;
                    out = rows("INSERT INTO ejercicios(usuario_id,nombre,estandar,base,tipo,seccion_id) VALUES(?,?,false,?,?,?) RETURNING id", uid, n, base, tipo, sid).get(0);
                } else if (p.equals("/api/ejercicios") && del) {
                    rows("DELETE FROM ejercicios WHERE id=? AND usuario_id=? AND estandar=false", Long.parseLong(q.get("id")), uid);
                    out = Map.of("ok", true);
                } else throw new Http(404, "Ruta no encontrada");
            }
        } catch (Http e) { code = e.code; out = Map.of("error", e.getMessage());
        } catch (IllegalArgumentException | JsonParseException | NullPointerException | IllegalStateException e) {
            code = 400; out = Map.of("error", e.getMessage() == null ? "Datos inválidos" : e.getMessage());
        } catch (Exception e) { e.printStackTrace(); code = 500; out = Map.of("error", "Error interno"); }
        byte[] bytes = G.toJson(out).getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(code, bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }
}
