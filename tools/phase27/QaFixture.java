package spd.qa;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Disposable loopback upstream/proxy only; no Firebase implementation or outbound VPN connection. */
public final class QaFixture {
    static final Gson GSON=new Gson();
    static final Path STATE=Path.of("/app/data/qa-fixture-users.json");
    static final Map<Long,JsonObject> USERS=new ConcurrentHashMap<>();
    static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    static void reply(HttpExchange x,int status,String type,byte[] body) throws Exception {
        x.getResponseHeaders().set("Content-Type",type);x.sendResponseHeaders(status,body.length);
        x.getResponseBody().write(body);x.close();
    }
    static synchronized void save() throws Exception {
        JsonArray array=new JsonArray();USERS.values().forEach(array::add);Files.writeString(STATE,GSON.toJson(array));
    }
    static void upstream(HttpExchange x) {
        try {
            String path=x.getRequestURI().getPath(),method=x.getRequestMethod();
            if(path.equals("/catalog")) { reply(x,200,"text/plain",QaFixture.class.getResourceAsStream("/catalog.csv").readAllBytes());return; }
            if(path.equals("/html")) { reply(x,200,"text/html",QaFixture.class.getResourceAsStream("/catalog.html").readAllBytes());return; }
            if(path.equals("/api/admin/token")) { reply(x,200,"application/json","{\"access_token\":\"synthetic-local-pg-session-only\",\"token_type\":\"bearer\"}".getBytes(StandardCharsets.UTF_8));return; }
            if (path.matches("/api/user/[0-9]+/subscription/xray")) {
                long id = Long.parseLong(path.split("/")[3]);
                if (!USERS.containsKey(id)) { reply(x,404,"application/json","{}".getBytes());return; }
                reply(x,200,"application/json",("""
                    {"remarks":"Synthetic VPN","inbounds":[{"tag":"socks","protocol":"socks","port":10808}],
                    "outbounds":[{"tag":"proxy","protocol":"vless","settings":{"vnext":[
                    {"address":"192.0.2.10","port":443,"users":[{"id":"00000000-0000-4000-8000-000000000001","encryption":"none"}]}]}}]}
                    """).getBytes(StandardCharsets.UTF_8));
                return;
            }
            JsonObject user=null;
            if(path.startsWith("/api/user/by-id/"))user=USERS.get(Long.parseLong(path.substring(path.lastIndexOf('/')+1)));
            if(path.startsWith("/api/user/by-username/")) {
                String name=path.substring(path.lastIndexOf('/')+1);user=USERS.values().stream().filter(v->v.get("username").getAsString().equals(name)).findFirst().orElse(null);
            }
            if(path.equals("/api/user") && method.equals("POST")) {
                user=JsonParser.parseString(new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8)).getAsJsonObject();
                long id=USERS.keySet().stream().mapToLong(Long::longValue).max().orElse(0)+1;
                user.addProperty("id",id);user.addProperty("used_traffic",0);USERS.put(id,user);save();
            } else if(method.equals("PUT") && user!=null) {
                JsonObject changes=JsonParser.parseString(new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8)).getAsJsonObject();
                JsonObject target=user;changes.entrySet().forEach(e->target.add(e.getKey(),e.getValue()));save();
            }
            if(user==null)reply(x,404,"application/json","{}".getBytes());
            else reply(x,200,"application/json",GSON.toJson(user).getBytes(StandardCharsets.UTF_8));
        } catch(Exception ignored) { try { reply(x,503,"application/json","{\"code\":\"QA_UPSTREAM_ERROR\"}".getBytes()); }catch(Exception suppressed){} }
    }
    static void proxy(HttpExchange x) {
        try {
            boolean dropRefresh = "true".equals(System.getenv("QA_DROP_REFRESH_ENABLED")) &&
                "POST".equals(x.getRequestMethod()) && "/__qa/drop-refresh".equals(x.getRequestURI().getPath());
            String path = dropRefresh ? "/v1/account/refresh/recoverable" : x.getRequestURI().toString();
            URI uri=URI.create(System.getenv().getOrDefault("QA_PROXY_TARGET","http://127.0.0.1:8080")+path);
            byte[] body=x.getRequestBody().readNBytes(65537);
            if(body.length>65536){reply(x,413,"text/plain",new byte[0]);return;}
            HttpRequest.Builder req=HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(60)).method(x.getRequestMethod(),body.length==0?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(body));
            x.getRequestHeaders().forEach((key,values)->{
                if(!Set.of("host","connection","content-length","upgrade","http2-settings","expect").contains(key.toLowerCase(Locale.ROOT)))
                    for(String value:values)req.header(key,value);
            });
            HttpResponse<byte[]> response=CLIENT.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
            if (dropRefresh && response.statusCode() == 200) { x.close(); return; }
            response.headers().map().forEach((key,values)->{if(!Set.of("content-length","transfer-encoding","connection").contains(key.toLowerCase(Locale.ROOT)))for(String value:values)x.getResponseHeaders().add(key,value);});
            x.getResponseHeaders().set("X-SPD-Validation-Only","true");
            x.sendResponseHeaders(response.statusCode(),response.body().length);x.getResponseBody().write(response.body());x.close();
        } catch(Exception ignored) { try {reply(x,503,"text/plain","QA_PROXY_UNAVAILABLE".getBytes());}catch(Exception suppressed){} }
    }
    public static void main(String[] args) throws Exception {
        if(!"true".equals(System.getenv("SPD_DISPOSABLE_QA")))throw new IllegalStateException("QA_ONLY_GUARD");
        boolean proxyOnly=args.length==1&&args[0].equals("proxy-only");
        if(proxyOnly&&!"http://api:8081".equals(System.getenv("QA_PROXY_TARGET")))throw new IllegalStateException("QA_TARGET_GUARD");
        if(!proxyOnly&&Files.exists(STATE))for(JsonElement element:JsonParser.parseString(Files.readString(STATE)).getAsJsonArray()){JsonObject value=element.getAsJsonObject();USERS.put(value.get("id").getAsLong(),value);}
        if(!proxyOnly) { HttpServer upstream=HttpServer.create(new InetSocketAddress("127.0.0.1",18080),0);upstream.createContext("/",QaFixture::upstream);upstream.setExecutor(Executors.newFixedThreadPool(4));upstream.start(); }
        HttpServer proxy=HttpServer.create(new InetSocketAddress("0.0.0.0",8081),0);proxy.createContext("/",QaFixture::proxy);proxy.setExecutor(Executors.newFixedThreadPool(4));proxy.start();
        System.out.println("DISPOSABLE_QA_UPSTREAM_READY");
    }
}
