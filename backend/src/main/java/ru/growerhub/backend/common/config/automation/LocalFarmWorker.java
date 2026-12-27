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
import ru.growerhub.backend.pump.contract.WateringExchange;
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
    private final String homeOrigin;
    private final Duration timeout;
    private final Map<Integer,WateringExchange.Page> wateringReceipts=new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer,ActivityReceipt> activityReceipts=new java.util.concurrent.ConcurrentHashMap<>();

    public LocalFarmWorker(AutomationFacade farms,DeviceFacade devices,ObjectProvider<MqttPublisher> mqtt,ObjectMapper json,Clock clock,
            @Value("${server.publicBaseUrl}") String homeOrigin, @Value("${deployment.local.gateway}") URI gateway,@Value("${deployment.local.exchange-timeout}") Duration timeout) {
        this.farms=farms; this.devices=devices; this.mqtt=mqtt; this.json=json; this.clock=clock;
        this.homeOrigin=ru.growerhub.backend.common.util.HomeWebOrigin.optional(homeOrigin);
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
            catch (ExchangeFailure ex) {
                if (ex.linkRevoked) farms.retireHomeLink(node);
                log.debug("Farm exchange postponed farm={} status={}",node.farmId(),ex.status);
            }
            catch (Exception ex) { log.debug("Local farm operation postponed farm={} reason={}",node.farmId(),ex.getClass().getSimpleName()); }
        }
    }
    private void step(NodeWork node) throws Exception {
        var policy=farms.localFarmPolicy(node.farmId());
        if (policy!=null) {
            boolean confirmed=true;
            for (String key : policy.devices()) {
                if (!boardPolicyConfirmed(key, policy.mode(), policy.revision(), policy.id().toString().replace("-", "")))
                    confirmed = false;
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
        var commissioned = "local".equals(node.authority()) ? farms.localCommissionedBoards(node) : java.util.List.<String>of();
        var batch = commissioned;
        if (commissioned.size() > 64) {
            int groups = (commissioned.size()+63)/64;
            int first = Math.floorMod(clock.instant().getEpochSecond()/30, groups)*64;
            batch = commissioned.subList(first, Math.min(first+64, commissioned.size()));
        }
        var receipt=post(node,"report",new Report(node.generation(),node.mode(),node.revision(),node.applied(),batch,homeOrigin,farms.managedHandoffSupported()));
        farms.receiveFarmReceipt(node,receipt);
        if (receipt.revision()!=node.revision()) return;
        for (var planned : receipt.pending()) {
            if (planned.keepLink()==null || planned.applyAfter().isAfter(clock.instant())) continue;
            managedHandoff(node,planned);
            return;
        }
        if (!"local".equals(node.authority()) || "autonomous".equals(node.mode())) return;
        for (var planned : receipt.pending()) {
            if (planned.applyAfter().isAfter(clock.instant()) || "cloud".equals(planned.mode())) continue;
            var claimed=post(node,"claim",new Transition(planned.id(),node.generation(),node.revision(),null));
            if (claimed.pending().stream().anyMatch(c -> c.id().equals(planned.id()))) farms.acceptFarmChange(node,planned);
            return;
        }
        if (receipt.generation().equals(node.generation()) && receipt.revision()==node.revision() &&
                "local".equals(receipt.authority()) && "reliability".equals(receipt.mode()) && receipt.registeredBoards()!=null) {
            for (String device : batch) {
                if (receipt.registeredBoards().contains(device) &&
                        boardPolicyConfirmed(device, "reliability", node.revision(), node.generation().toString().replace("-", "")))
                    farms.confirmCloudBoard(node, device);
            }
        }
        try {
            var samples = farms.localFarmReadings(node);
            long started = System.nanoTime();
            var ack = post(node,"report?observations",samples,ObservationReceipt.class,32768);
            if (node.generation().equals(ack.generation()) && Long.valueOf(node.revision()).equals(ack.revision()) && ack.windows() != null) {
                for (var window : ack.windows()) {
                    if (window.validForMillis() <= 0 || window.validForMillis() > 60000) continue;
                    try {
                        farms.applyCoordinatorJoin(node, window, started + Duration.ofMillis(window.validForMillis()).toNanos());
                    } catch (RuntimeException e) { log.debug("Komanda sopryazheniya otklonena farm={}",node.farmId()); }
                }
            }
            farms.confirmFarmReadings(node,samples,ack);
            if (node.generation().equals(ack.generation()) && Long.valueOf(node.revision()).equals(ack.revision()) && ack.inventories()!=null) {
                for (var request : ack.inventories()) sendInventory(node, request);
            }
        } catch (java.io.IOException | RuntimeException ex) {
            log.debug("Farm readings exchange postponed farm={} reason={}",node.farmId(),ex.getClass().getSimpleName());
        }
        boolean extendedSettings=false;
        try {
            var poll=farms.devicePoll(node);
            long start=System.nanoTime();
            var batchCommands=post(node,"report?device-commands",poll,DeviceBatch.class,32768);
            if (node.generation().equals(batchCommands.generation()) && node.revision()==batchCommands.revision() && batchCommands.commands()!=null) {
                extendedSettings=true;
                for (var delivery:batchCommands.commands()) {
                    if (delivery.validForMillis()<=0 || delivery.validForMillis()>60000) continue;
                    DeviceAnswer answer;
                    try {
                        answer=farms.applyHomeCommand(node,delivery.command(),start+Duration.ofMillis(delivery.validForMillis()).toNanos());
                    } catch (ru.growerhub.backend.common.contract.DomainException ex) {
                        answer=new DeviceAnswer(delivery.command().id(),null,ex.getMessage());
                    } catch (RuntimeException ex) {
                        answer=new DeviceAnswer(delivery.command().id(),null,"Домашний сервер не смог выполнить команду");
                    }
                    post(node,"report?device-result",new DeviceAck(node.generation(),node.revision(),answer),Boolean.class,32);
                }
            }
        } catch (java.io.IOException | RuntimeException ex) {
            log.debug("Obmen ruchnymi komandami otlozhen farm={} reason={}",node.farmId(),ex.getClass().getSimpleName());
        }
        // Fakt poliva otdelen ot prava upravleniya i ot otpravki pokazanii.
        try {
            var history=farms.localWateringHistory(node,wateringReceipts.get(node.farmId()));
            var reply=post(node,"report?watering",history,WateringExchange.Page.class,1048576);
            var ack=farms.receiveWateringHistory(node,reply);
            if (ack.receipt().empty()) wateringReceipts.remove(node.farmId());
            else wateringReceipts.put(node.farmId(),ack);
        } catch (ExchangeFailure e) {
            if (e.linkRevoked) throw e;
            log.debug("Obmen istoriej poliva otlozhen farm={} status={}",node.farmId(),e.status);
        } catch (java.io.IOException | RuntimeException e) {
            log.debug("Obmen istoriej poliva otlozhen farm={} reason={}",node.farmId(),e.getClass().getSimpleName());
        }
        syncSettings(node,extendedSettings);
        var activity=farms.localFarmActivity(node,activityReceipts.get(node.farmId()));
        activityReceipts.put(node.farmId(),post(node,"report?activity",activity,ActivityReceipt.class,32768));
    }

    private boolean syncSettings(NodeWork node,boolean extended) throws Exception {
        var settings=farms.localFarmSettings(node,extended);
        var receipt=post(node,"settings",settings,SettingsReceipt.class,1048576);
        return farms.receiveFarmSettings(node,settings,receipt) && receipt.conflicts().isEmpty();
    }

    private HandoffReceipt handoff(NodeWork node,Change change,String step,com.fasterxml.jackson.databind.node.ObjectNode runtime) throws Exception {
        return post(node,"report?handoff",new HandoffRequest(node.generation(),change.id(),node.revision(),step,runtime),
                HandoffReceipt.class,2097152);
    }

    private void managedHandoff(NodeWork node,Change change) throws Exception {
        farms.beginHomeHandoff(node,change);
        boolean toCloud="cloud".equals(change.mode());
        if (toCloud && !syncSettings(node,true)) return;
        var grant=handoff(node,change,"claim",null);
        if (grant.status().revision()>node.revision()) {
            farms.confirmHomeHandoff(node,change,grant.status());
            return;
        }
        if (!toCloud && !syncSettings(node,true)) return;
        var current=farms.prepareHomeHandoff(node,change,grant.runtime());
        if (current.route()==null) return;
        if ("local".equals(current.route())) handoff(node,change,"route",null);
        var runtime=farms.verifyHomeHandoff(node,change);
        var result=handoff(node,change,"finish",runtime);
        farms.confirmHomeHandoff(node,change,result.status());
    }

    private void sendInventory(NodeWork node, InventoryRequest request) throws Exception {
        var devices = farms.localCoordinatorInventory(node, request);
        int start = 0;
        do {
            int end = start;
            int bytes = 0;
            while (end < devices.size() && end - start < 32) {
                int size = json.writeValueAsBytes(devices.get(end)).length;
                if (size > 900000) throw new java.io.IOException("Inventory item too large");
                if (end > start && bytes + size > 900000) break;
                bytes += size;
                end++;
            }
            post(node,"report?zigbee-catalog",new InventoryPage(node.generation(),node.revision(),request,
                    devices.subList(start,end),end == devices.size()),Boolean.class,32);
            start = end;
        } while (start < devices.size());
    }

    private boolean boardPolicyConfirmed(String device, String mode, long revision, String correlation) {
        var state = devices.getShadowState(device);
        var firmware = devices.getFirmwareStatus(device);
        if (firmware == null || !firmware.online() || state == null || !"local".equals(state.brokerRoute())) return false;
        if (mode.equals(state.brokerMode()) && Long.valueOf(revision).equals(state.brokerPolicyRevision())) return true;
        var publisher = mqtt.getIfAvailable();
        if (publisher != null) publisher.publishCmd(device, Map.of("type","broker.policy","mode",mode,
                "revision",revision,"correlation_id",correlation));
        return false;
    }

    private static class ExchangeFailure extends java.io.IOException {
        private final int status;
        private final boolean linkRevoked;
        ExchangeFailure(int status,boolean linkRevoked) {
            super("Exchange status "+status);
            this.status=status; this.linkRevoked=linkRevoked;
        }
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
            if (response.statusCode()!=200) {
                int status=response.statusCode();
                boolean revoked=false;
                if (status==403) {
                    var failure=stream.readNBytes(1024);
                    try {
                        revoked="Недействительная привязка".equals(json.readTree(failure).path("detail").asText());
                    } catch (java.io.IOException ignored) { }
                }
                throw new ExchangeFailure(status,revoked);
            }
            byte[] bytes=stream.readNBytes(limit+1);
            if(bytes.length>limit) throw new java.io.IOException("Exchange response too large");
            return json.readValue(bytes,type);
        }
    }
}
