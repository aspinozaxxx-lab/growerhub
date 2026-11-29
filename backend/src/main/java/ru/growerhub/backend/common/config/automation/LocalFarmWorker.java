package ru.growerhub.backend.common.config.automation;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.device.DeviceFacade;
import ru.growerhub.backend.mqtt.MqttPublisher;

@Component
@ConditionalOnProperty(name="deployment.local.enabled",havingValue="true")
public class LocalFarmWorker {
    private static final Logger log=LoggerFactory.getLogger(LocalFarmWorker.class);
    private final AutomationFacade farms;
    private final DeviceFacade devices;
    private final ObjectProvider<MqttPublisher> mqtt;
    private final ObjectMapper json;
    private final Clock clock;
    private final HttpClient client;
    private final URI gateway;
    private final Duration timeout;

    public LocalFarmWorker(AutomationFacade farms,DeviceFacade devices,ObjectProvider<MqttPublisher> mqtt,ObjectMapper json,Clock clock,
            @Value("${deployment.local.gateway}") URI gateway,@Value("${deployment.local.exchange-timeout}") Duration timeout) {
        this.farms=farms; this.devices=devices; this.mqtt=mqtt; this.json=json; this.clock=clock;
        this.gateway=gateway; this.timeout=timeout;
        this.client=HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }
    @Bean(destroyMethod="shutdownNow")
    @ConditionalOnProperty(name="deployment.local.observe-only",havingValue="true")
    java.util.concurrent.ScheduledExecutorService observationExchange(@Value("${deployment.local.exchange-period}") Duration period) {
        var scheduler=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("farm-observation").factory());
        scheduler.scheduleWithFixedDelay(() -> {
            try { tick(); } catch (RuntimeException e) { log.debug("Farm observation exchange postponed",e); }
        },period.toMillis(),period.toMillis(),java.util.concurrent.TimeUnit.MILLISECONDS);
        return scheduler;
    }
    @Scheduled(fixedDelayString="${deployment.local.exchange-period}")
    public void tick() {
        for (var node : farms.localNodes()) {
            try { step(node); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            catch (Exception ex) { log.debug("Local farm operation postponed farm={} reason={}",node.farmId(),ex.getClass().getSimpleName()); }
        }
    }
    private void step(NodeWork node) throws Exception {
        var policy=farms.localFarmPolicy(node.farmId());
        if (policy!=null) {
            boolean confirmed=true;
            for (String key : policy.devices()) {
                var state=devices.getShadowState(key);
                var fw=devices.getFirmwareStatus(key);
                if (fw==null || !fw.online() || state==null || !"local".equals(state.brokerRoute())) { confirmed=false; continue; }
                if (policy.mode().equals(state.brokerMode()) && Long.valueOf(policy.revision()).equals(state.brokerPolicyRevision())) continue;
                confirmed=false;
                var publisher=mqtt.getIfAvailable();
                if (publisher!=null) publisher.publishCmd(key,Map.of("type","broker.policy","mode",policy.mode(),
                        "revision",policy.revision(),"correlation_id",policy.id().toString().replace("-","")));
            }
            if (confirmed) farms.confirmFarmPolicy(node.farmId(),policy);
            return;
        }
        if (node.token()==null || ("autonomous".equals(node.mode()) && !farms.takeAutonomyReceipt(node))) return;
        if ("unassigned".equals(node.authority()) && node.checkpoint()!=null) {
            if (!farms.readyForGrant(node)) return;
            var grant=post(node,"grant",new Transition(null,node.generation(),node.revision(),node.checkpoint()));
            farms.receiveFarmReceipt(node,grant);
            return;
        }
        var receipt=post(node,"report",new Report(node.generation(),node.mode(),node.revision(),node.applied()));
        farms.receiveFarmReceipt(node,receipt);
        if (!"local".equals(node.authority()) || "autonomous".equals(node.mode())) return;
        for (var planned : receipt.pending()) {
            if (planned.applyAfter().isAfter(clock.instant()) || "cloud".equals(planned.mode())) continue;
            var claimed=post(node,"claim",new Transition(planned.id(),node.generation(),node.revision(),null));
            if (claimed.pending().stream().anyMatch(c -> c.id().equals(planned.id()))) farms.acceptFarmChange(node,planned);
            return;
        }
        var settings=farms.localFarmSettings(node);
        var confirmed=post(node,"settings",settings,SettingsReceipt.class,1048576);
        farms.receiveFarmSettings(node,settings,confirmed);
    }
    private Receipt post(NodeWork node,String operation,Object body) throws Exception {
        return post(node,operation,body,Receipt.class,32768);
    }
    private <T> T post(NodeWork node,String operation,Object body,Class<T> type,int limit) throws Exception {
        var target=gateway.resolve("/api/farm-node/"+node.farmId()+"/"+operation);
        var request=HttpRequest.newBuilder(target).timeout(timeout).header("Content-Type","application/json")
                .header("X-Farm-Link",node.token()).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofInputStream());
        try (var stream=response.body()) {
            if (response.statusCode()!=200) throw new java.io.IOException("Exchange status "+response.statusCode());
            byte[] bytes=stream.readNBytes(limit+1);
            if(bytes.length>limit) throw new java.io.IOException("Exchange response too large");
            return json.readValue(bytes,type);
        }
    }
}
