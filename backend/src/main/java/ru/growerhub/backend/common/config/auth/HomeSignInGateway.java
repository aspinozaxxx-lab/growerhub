package ru.growerhub.backend.common.config.auth;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.growerhub.backend.auth.contract.*;
import ru.growerhub.backend.common.contract.DomainException;

@Component
public class HomeSignInGateway implements HomeSignIn.Gateway {
    private final URI gateway;
    private final Duration timeout;
    private final ObjectMapper json;
    private final HttpClient http;

    public HomeSignInGateway(@Value("${deployment.local.gateway}") URI gateway,
            @Value("${deployment.local.exchange-timeout}") Duration timeout, ObjectMapper json) {
        this.gateway = gateway;
        this.timeout = timeout;
        this.json = json;
        http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public HomeSignIn.RequestId register(int farm, String link, HomeSignIn.Start request) {
        return exchange(farm, link, "start", request, HomeSignIn.RequestId.class);
    }

    public HomeAccount redeem(int farm, String link, HomeSignIn.Grant grant) {
        return exchange(farm, link, "redeem", grant, HomeAccount.class);
    }

    private <T> T exchange(int farm, String link, String operation, Object body, Class<T> type) {
        var url = gateway.resolve("/api/farm-node/" + farm + "/report?home-login=" + operation);
        try {
            var request = HttpRequest.newBuilder(url).timeout(timeout).header("X-Farm-Link",link)
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var reply = http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = reply.body()) {
                if (reply.statusCode() != 200) throw new DomainException("conflict","Вход не подтверждён. Попробуйте снова или войдите по паролю");
                byte[] data = stream.readNBytes(4097);
                if (data.length > 4096) throw new java.io.IOException();
                return json.readValue(data,type);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DomainException("conflict","Вход прерван");
        } catch (java.io.IOException e) {
            throw new DomainException("conflict","Сайт GrowerHub недоступен. Дома можно войти по паролю");
        }
    }
}
