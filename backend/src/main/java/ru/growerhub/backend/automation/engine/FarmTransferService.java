package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.contract.FarmExecutionData.Pairing;
import ru.growerhub.backend.automation.contract.FarmExecutionData.Snapshot;
import ru.growerhub.backend.common.contract.DomainException;

@Service
public class FarmTransferService {
    private final ObjectMapper json;
    private final Path cache;
    private final Path script;
    private final Path updater;
    private final String databaseUrl;
    private final String databaseUser;
    private final String databasePassword;

    public FarmTransferService(ObjectMapper json, @Value("${deployment.local.snapshot-directory}") Path cache,
            @Value("${deployment.local.snapshot-script}") Path script, @Value("${deployment.local.updater-directory}") Path updater,
            @Value("${spring.datasource.url}") String databaseUrl, @Value("${spring.datasource.username:}") String databaseUser,
            @Value("${spring.datasource.password:}") String databasePassword) {
        this.json=json; this.cache=cache; this.script=script; this.updater=updater;
        this.databaseUrl=databaseUrl; this.databaseUser=databaseUser; this.databasePassword=databasePassword;
    }

    public Snapshot snapshot(int owner,int farm,UUID generation,long revision,String kind) {
        if (!Set.of("observation","handover").contains(kind) || !databaseUrl.startsWith("jdbc:postgresql://"))
            throw new DomainException("conflict","Передача данных недоступна");
        Path stored=cache.resolve(farm+"-"+generation+"-"+revision+"-"+kind+".json");
        try {
            if (!Files.isRegularFile(stored, LinkOption.NOFOLLOW_LINKS)) {
                Path work=Files.createTempDirectory(cache,"transfer-");
                Path temp=work.resolve("farm.json");
                Process child=null;
                try {
                    var db=URI.create(databaseUrl.substring(5));
                    var process=new ProcessBuilder("/usr/bin/python3",script.toString(),"capture","--owner",String.valueOf(owner),
                            "--farm",String.valueOf(farm),"--kind",kind,temp.toString());
                    var env=process.environment();
                    env.put("PGHOST",db.getHost()); env.put("PGPORT",String.valueOf(db.getPort()>0?db.getPort():5432));
                    env.put("PGDATABASE",db.getPath().substring(1)); env.put("PGUSER",databaseUser); env.put("PGPASSWORD",databasePassword);
                    process.redirectOutput(ProcessBuilder.Redirect.DISCARD); process.redirectError(ProcessBuilder.Redirect.DISCARD);
                    child=process.start();
                    if (!child.waitFor(55,TimeUnit.SECONDS) || child.exitValue()!=0 || Files.size(temp)>128L*1024*1024)
                        throw new IOException();
                    Files.move(temp,stored,StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    if (child!=null && child.isAlive()) {
                        var descendants=child.descendants().toList();
                        descendants.forEach(ProcessHandle::destroy);
                        child.destroy();
                        if (!child.waitFor(2,TimeUnit.SECONDS)) child.destroyForcibly().waitFor(2,TimeUnit.SECONDS);
                        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
                    }
                    Files.deleteIfExists(temp); Files.deleteIfExists(work);
                }
            }
            var digest=MessageDigest.getInstance("SHA-256");
            try (var stream=new DigestInputStream(Files.newInputStream(stored),digest)) { stream.transferTo(java.io.OutputStream.nullOutputStream()); }
            return new Snapshot(stored,HexFormat.of().formatHex(digest.digest()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DomainException("conflict","Подготовка снимка прервана");
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            throw new DomainException("conflict","Не удалось подготовить снимок фермы. Проверьте незавершённые команды и повторите попытку");
        }
    }

    public void forget(int farm,UUID generation) {
        if (!Files.isDirectory(cache)) return;
        try (var entries=Files.newDirectoryStream(cache,farm+"-"+generation+"-*.json")) {
            for (Path entry:entries) Files.deleteIfExists(entry);
        } catch (IOException e) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Farm transfer cache cleanup postponed for farm {}",farm);
        }
    }

    public ObjectNode status() {
        var path=updater.resolve("state/transfer.json");
        try {
            if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) return json.createObjectNode().put("stage","idle");
            if (Files.size(path)>4096) throw new IOException();
            return (ObjectNode)json.readTree(path.toFile());
        } catch (IOException e) { throw new DomainException("conflict","Не удалось прочитать состояние передачи"); }
    }

    public ObjectNode request(Pairing pairing,String action) {
        var directory=updater.resolve("requests");
        ObjectNode body=pairing==null ? json.createObjectNode() : json.valueToTree(pairing);
        body.put("action",action);
        try {
            var temp=Files.createTempFile(directory,".transfer-",".tmp");
            try {
                Files.write(temp,json.writeValueAsBytes(body));
                Files.createLink(directory.resolve("transfer"),temp);
            } finally { Files.deleteIfExists(temp); }
        } catch (FileAlreadyExistsException e) {
            throw new DomainException("conflict","Передача уже выполняется");
        } catch (IOException e) {
            throw new DomainException("conflict","Служба переноса на локальном сервере недоступна");
        }
        return json.createObjectNode().put("stage","queued");
    }
}
