package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.common.contract.DomainException;

@Service
public class FarmReleaseService {
    private final ObjectMapper json;
    private final Path catalog;
    private final Path updater;

    public FarmReleaseService(ObjectMapper json,@Value("${deployment.local.releases-directory}") Path catalog,
                              @Value("${deployment.local.updater-directory}") Path updater) {
        this.json=json; this.catalog=catalog; this.updater=updater;
    }
    public Path artifact(String file) {
        if (!"latest.json".equals(file) && !file.matches("[a-f0-9]{64}\\.tgz")) throw new DomainException("not_found","Выпуск не найден");
        var path=catalog.resolve(file);
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new DomainException("not_found","Выпуск ещё не опубликован");
        return path;
    }
    public ObjectNode status() {
        var path=updater.resolve("state/status.json");
        try {
            if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) return json.createObjectNode().put("stage","idle");
            if (Files.size(path)>16384) throw new IOException();
            return (ObjectNode)json.readTree(path.toFile());
        } catch (IOException e) { throw new DomainException("conflict","Не удалось прочитать состояние обновления"); }
    }
    public ObjectNode request(FarmExecutionEntity f,String action,String release,boolean online) {
        if (!Set.of("check","download","update","install","cancel").contains(action)) throw new DomainException("bad_request","Выберите действие с обновлением");
        if (Set.of("check","download","update").contains(action) && (!online || f.nodeToken==null))
            throw new DomainException("conflict","Для загрузки выпуска подключите аккаунт и включите обмен с облаком");
        var state=status();
        if (Set.of("install","download","update").contains(action) && (release==null || !release.matches("[0-9a-f]{64}") ||
                !release.equals(state.path("availableId").asText()))) throw new DomainException("conflict","Проверьте доступную версию ещё раз");
        if ("install".equals(action) && !state.path("downloaded").asBoolean()) throw new DomainException("conflict","Сначала скачайте выпуск");
        if ("cancel".equals(action) && Set.of("installing","verifying","restoring").contains(state.path("stage").asText()))
            throw new DomainException("conflict","Установка уже началась");
        var queue=updater.resolve("requests");
        var body=json.createObjectNode().put("action",action).put("release",release).put("farm",f.farmId).put("generation",f.generation.toString());
        if (Set.of("check","download","update").contains(action)) body.put("token",f.nodeToken);
        try {
            var tmp=Files.createTempFile(queue,".request-",".tmp");
            try {
                Files.write(tmp,json.writeValueAsBytes(body));
                Files.createLink(queue.resolve("cancel".equals(action)?"cancel":"job"),tmp);
            } finally { Files.deleteIfExists(tmp); }
        } catch (FileAlreadyExistsException e) {
            if (!"cancel".equals(action)) throw new DomainException("conflict","Уже выполняется запрос на обновление");
        } catch (IOException e) { throw new DomainException("conflict","Служба обновлений недоступна"); }
        return state.put("queued",true);
    }
}
