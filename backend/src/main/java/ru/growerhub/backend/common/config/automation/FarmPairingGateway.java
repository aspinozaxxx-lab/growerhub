package ru.growerhub.backend.common.config.automation;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.growerhub.backend.automation.contract.FarmExecutionData;
import ru.growerhub.backend.common.contract.DomainException;

@Component
public class FarmPairingGateway implements FarmExecutionData.PairingGateway {
    private final URI url;
    private final ObjectMapper json;
    private final Duration timeout;
    private final HttpClient client;
    public FarmPairingGateway(@Value("${deployment.local.gateway}") URI url,@Value("${deployment.local.exchange-timeout}") Duration timeout,ObjectMapper json) {
        this.url=url.resolve("/api/farm-pair/redeem"); this.json=json; this.timeout=timeout;
        client=HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }
    public FarmExecutionData.Pairing redeem(String code) {
        try {
            var request=HttpRequest.newBuilder(url).timeout(timeout).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("code",code)))).build();
            var result=client.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try (var stream=result.body()) {
                if (result.statusCode()!=200) throw new DomainException("conflict","Код уже использован или истёк. Получите новый код на сайте");
                var bytes=stream.readNBytes(2049);
                if (bytes.length>2048) throw new java.io.IOException();
                return json.readValue(bytes,FarmExecutionData.Pairing.class);
            }
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new DomainException("conflict","Подключение прервано"); }
        catch(java.io.IOException e) { throw new DomainException("conflict","Сайт пока недоступен. Проверьте подключение"); }
    }
}
