package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

@Component
final class CrmTransport {
    private final Db db;
    private final CrmBudget budget;
    private final Set<String> hosts;
    private final CredentialCipher credentials;
    private final SecureRandom random=new SecureRandom();
    private final org.apache.hc.client5.http.impl.classic.CloseableHttpClient http;

    CrmTransport(Db db,CrmBudget budget,@Value("${routebridge.crm-hosts}") String hosts,@Value("${routebridge.key}") String key) {
        this.db=db; this.budget=budget; this.credentials=new CredentialCipher(key);
        this.hosts=new HashSet<>(Arrays.stream(hosts.split(",")).map(String::strip)
            .map(value->value.toLowerCase(Locale.ROOT)).filter(value->!value.isEmpty()).toList());
        var addresses=new DnsResolver() {
            @Override public InetAddress[] resolve(String host) throws UnknownHostException {
                if (!CrmTransport.this.hosts.contains(host.toLowerCase(Locale.ROOT))) throw new UnknownHostException();
                InetAddress[] resolved=InetAddress.getAllByName(host);
                if (Arrays.stream(resolved).anyMatch(ip->!publicAddress(ip))) throw new UnknownHostException();
                return resolved;
            }
            @Override public String resolveCanonicalHostname(String host) throws UnknownHostException {
                if (!CrmTransport.this.hosts.contains(host.toLowerCase(Locale.ROOT))) throw new UnknownHostException();
                return host;
            }
        };
        var pool=PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(addresses)
            .setDefaultConnectionConfig(org.apache.hc.client5.http.config.ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofSeconds(5)).setSocketTimeout(Timeout.ofSeconds(15)).build())
            .setMaxConnTotal(12).setMaxConnPerRoute(2).build();
        http=HttpClients.custom().setConnectionManager(pool).disableRedirectHandling().disableAutomaticRetries()
            .disableCookieManagement().disableContentCompression().setDefaultRequestConfig(RequestConfig.custom()
                .setResponseTimeout(Timeout.ofSeconds(15)).setConnectionRequestTimeout(Timeout.ofSeconds(4)).build()).build();
    }

    static boolean publicAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
            || addr.isSiteLocalAddress() || addr.isMulticastAddress()) return false;
        byte[] ip=addr.getAddress();
        if (ip.length==16) {
            int a=Byte.toUnsignedInt(ip[0]),b=Byte.toUnsignedInt(ip[1]);
            return (a&0xe0)==0x20 && !(a==0x20 && b==2)
                && !(a==0x20 && b==1 && Byte.toUnsignedInt(ip[2])<0x20 || a==0x20 && b==1 && ip[2]==13 && ip[3]==(byte)0xb8);
        }
        int a=Byte.toUnsignedInt(ip[0]),b=Byte.toUnsignedInt(ip[1]),c=Byte.toUnsignedInt(ip[2]);
        return a>=1 && a<=223 && a!=127 && !(a==100 && b>=64 && b<=127) && !(a==198 && (b==18 || b==19))
            && !(a==192 && b==0 && (c==0 || c==2)) && !(a==198 && b==51 && c==100) && !(a==203 && b==0 && c==113);
    }

    String host(String value,String provider) {
        String host=value.strip().toLowerCase(Locale.ROOT);
        boolean kommoDomain=host.equals("kommo.com")||host.endsWith(".kommo.com");
        if (!host.matches("[a-z0-9](?:[a-z0-9.-]{1,190})[a-z0-9]") || host.contains("..") || !hosts.contains(host)
            || kommoDomain!=provider.equals("KOMMO")
            || provider.equals("AMOCRM") && !host.endsWith(".amocrm.ru")
            || provider.equals("KOMMO") && (host.equals("www.kommo.com") || !host.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.kommo\\.com")))
            throw Problem.bad("CRM_HOST_NOT_APPROVED");
        return host;
    }

    String seal(UUID id,JsonNode value) {
        return credentials.seal(id.toString(),db.write(value).getBytes(StandardCharsets.UTF_8));
    }

    JsonNode open(UUID id,String value) {
        try {
            return db.json.readTree(credentials.open(id.toString(),value));
        } catch (IOException error) {
            throw Problem.unavailable("CREDENTIAL_DECRYPTION_FAILED");
        }
    }

    String secret() {
        var bytes=new byte[32];random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    JsonNode call(String provider,String host,String method,String path,JsonNode body,String token) {
        return call(provider,host,method,path,body,token,null);
    }

    JsonNode call(String provider,String host,String method,String path,JsonNode body,String token,String integrationId) {
        URI uri=URI.create("https://"+host(host,provider)+path);
        if (!uri.getHost().equals(host) || uri.getRawUserInfo()!=null || uri.getFragment()!=null) throw Problem.bad("INVALID_CRM_DESTINATION");
        var request=new HttpUriRequestBase(method,uri);
        if (token!=null) request.setHeader("Authorization","Bearer "+token);
        if (body!=null) request.setEntity(new StringEntity(db.write(body),ContentType.APPLICATION_JSON));
        var limits=CrmBudget.request(provider,host,path,integrationId);
        budget.acquire(limits);
        try {
            return http.execute(request,response->response(limits,response));
        } catch (IOException error) {
            throw Problem.unavailable("CRM_CONNECTION_FAILED");
        }
    }

    JsonNode response(CrmBudget.Request limits,ClassicHttpResponse response) throws IOException {
        int status=response.getCode();
        if (status==204) return db.json.nullNode();
        JsonNode payload=db.json.createObjectNode();
        boolean hasDocument=false;
        if (limits.method()!=null || status>=200 && status<300) {
            var entity=response.getEntity();
            if (entity!=null && status!=204) {
                try (var stream=entity.getContent()) {
                    byte[] bytes=stream.readNBytes(4_194_305);
                    if (bytes.length>4_194_304) throw Problem.unavailable("CRM_RESPONSE_LIMIT");
                    if (bytes.length>0) {
                        try {
                            JsonNode document=db.json.readTree(bytes);
                            if (document!=null && document.isContainerNode()) {
                                payload=document;
                                hasDocument=true;
                            }
                        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                            if (status<300) throw Problem.unavailable("CRM_INVALID_RESPONSE");
                        }
                    }
                }
            }
        }
        var error=payload.path("error");
        String code=error.isObject()?error.path("code").asText():error.asText();
        if (limits.method()!=null) {
            if ("QUERY_LIMIT_EXCEEDED".equals(code)) throw pause(limits.requestGates(),retryAfter(response,30));
            if (Set.of("OPERATION_TIME_LIMIT","BITRIX_REST_V3_EXCEPTION_RATELIMITEXCEPTION").contains(code))
                throw pause(List.of(limits.method()),retryAfter(response,300));
            switch (code) {
                case "expired_token", "INVALID_CREDENTIALS", "NO_AUTH_FOUND" ->
                    throw new Problem(401,"CRM_REAUTH_REQUIRED",Map.of());
                case "ACCESS_DENIED", "insufficient_scope", "REST_API_ACCESS_DENIED", "200040300010",
                    "BITRIX_REST_V3_EXCEPTION_ACCESSDENIEDEXCEPTION", "BITRIX_REST_V3_EXCEPTION_INSUFFICIENTSCOPEEXCEPTION" ->
                    throw new Problem(403,"CRM_PERMISSION_LOST",Map.of());
                case "NOT_FOUND", "CRM_ITEM_NOT_FOUND", "BITRIX_REST_V3_EXCEPTION_ENTITYNOTFOUNDEXCEPTION", "200540400001" ->
                    throw Problem.missing("CRM_OBJECT_NOT_VISIBLE");
                case "ERROR_METHOD_NOT_FOUND", "BITRIX_REST_V3_EXCEPTION_METHODNOTFOUNDEXCEPTION" ->
                    throw Problem.bad("BITRIX_METHOD_UNAVAILABLE");
                case "BITRIX_REST_V3_EXCEPTION_LIMITER_QUERYTIMELIMITEXCEPTION" ->
                    throw pause(List.of(limits.method()),retryAfter(response,30));
            }
            var time=payload.path("time");
            if (status>=200 && status<300 && time.path("operating").asDouble(0)>=360) {
                long reset=time.path("operating_reset_at").asLong(0);
                long wait=reset-Instant.now().getEpochSecond();
                if (reset==0 || wait>0) budget.pause(List.of(limits.method()),reset==0?60:(int)Math.clamp(wait,1,600));
            }
        }
        if (status==429) throw pause(limits.requestGates(),retryAfter(response,30));
        if (status==401) throw new Problem(401,"CRM_REAUTH_REQUIRED",Map.of());
        if (status==402 && limits.integration()!=null) throw new Problem(402,"CRM_SUBSCRIPTION_EXPIRED",Map.of());
        if (status==402 || status==403) throw new Problem(403,"CRM_PERMISSION_LOST",Map.of());
        if (status==404) throw Problem.missing("CRM_OBJECT_NOT_VISIBLE");
        if (status>=500) throw Problem.unavailable("CRM_TEMPORARY_FAILURE");
        if (status<200 || status>=300) throw Problem.bad("CRM_REQUEST_REJECTED");
        if (!hasDocument) throw Problem.unavailable("CRM_INVALID_RESPONSE");
        if (limits.method()!=null && payload.has("error")) throw Problem.bad("BITRIX_REQUEST_REJECTED");
        return payload;
    }

    private Crm.RateLimit pause(List<CrmBudget.Gate> scopes,int seconds) {
        budget.pause(scopes,seconds);
        return new Crm.RateLimit(seconds,false);
    }

    private static int retryAfter(ClassicHttpResponse response,int fallback) {
        var header=response.getFirstHeader("Retry-After");
        if (header==null) return fallback;
        String value=header.getValue().strip();
        try {
            return (int)Math.clamp(Long.parseLong(value),1,Integer.MAX_VALUE);
        } catch (NumberFormatException notSeconds) {
            try {
                var remaining=Duration.between(Instant.now(),ZonedDateTime.parse(value,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return (int)Math.clamp(remaining.getSeconds()+(remaining.getNano()==0?0:1),1,Integer.MAX_VALUE);
            } catch (DateTimeParseException invalid) {
                return fallback;
            }
        }
    }
}
