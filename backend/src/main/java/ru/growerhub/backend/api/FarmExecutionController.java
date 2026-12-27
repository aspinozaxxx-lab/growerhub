package ru.growerhub.backend.api;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.pump.contract.WateringExchange;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.common.contract.AuthenticatedUser;

@RestController
public class FarmExecutionController {
    private final AutomationFacade automation;
    public FarmExecutionController(AutomationFacade automation) { this.automation = automation; }
    @PostMapping("/api/automation/local/connect")
    public Object importFarm(@AuthenticationPrincipal AuthenticatedUser owner,@RequestBody Code code) {
        return automation.importLocalFarm(owner,code.code());
    }
    @GetMapping("/api/automation/local/transfer")
    public Object transfer(@AuthenticationPrincipal AuthenticatedUser owner) { return automation.transferStatus(owner); }
    @PostMapping("/api/automation/local/standalone")
    public Object standalone(@AuthenticationPrincipal AuthenticatedUser owner) { return automation.prepareOfflineFarm(owner); }
    @PostMapping("/api/automation/farms/{farm}/execution/takeover")
    public Object takeover(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser owner) {
        return automation.startLocalHandover(farm,owner);
    }
    @PostMapping("/api/farm-node/{farm}/begin")
    public Status begin(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestHeader("X-Farm-Generation") UUID generation) {
        return automation.beginNodeTransfer(farm,link,generation);
    }
    @PostMapping("/api/farm-node/{farm}/enroll")
    public void enroll(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestHeader("X-Farm-Generation") UUID generation,
            @RequestBody ru.growerhub.backend.device.contract.DeviceBrokerProfile profile) {
        automation.enrollNodeDevice(farm,link,generation,profile);
    }
    @GetMapping("/api/farm-node/{farm}/snapshot/{kind}")
    public ResponseEntity<org.springframework.core.io.FileSystemResource> snapshot(@PathVariable int farm,@PathVariable String kind,
            @RequestHeader("X-Farm-Link") String link,@RequestHeader("X-Farm-Generation") UUID generation) {
        var snapshot=automation.transferSnapshot(farm,link,generation,kind);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Snapshot-SHA256",snapshot.checksum())
                .contentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM).body(new org.springframework.core.io.FileSystemResource(snapshot.file()));
    }
    @PostMapping("/api/automation/farms/{farm}/execution/code")
    public ResponseEntity<Code> code(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser owner) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.createFarmCode(farm,owner));
    }
    @PostMapping("/api/automation/farms/{farm}/execution/connect")
    public Status connect(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser owner,@RequestBody Code code) {
        return automation.connectFarmCode(farm,owner,code.code());
    }
    @PostMapping("/api/farm-pair/redeem")
    public ResponseEntity<Pairing> redeem(@RequestBody Code code) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.redeemFarmCode(code.code()));
    }

    @GetMapping("/api/automation/farms/{farm}/execution")
    public Status status(@PathVariable int farm, @AuthenticationPrincipal AuthenticatedUser user) {
        return automation.farmExecution(farm,user);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/changes")
    public Status plan(@PathVariable int farm, @AuthenticationPrincipal AuthenticatedUser user, @RequestBody Plan change) {
        return automation.planFarmExecution(farm,user,change);
    }
    @DeleteMapping("/api/automation/farms/{farm}/execution/changes/{id}")
    public Status cancel(@PathVariable int farm, @PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUser user) {
        return automation.cancelFarmExecution(farm,user,id);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/pair")
    public ResponseEntity<Pairing> pair(@PathVariable int farm, @AuthenticationPrincipal AuthenticatedUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.pairFarmNode(farm,user));
    }
    @PostMapping(value="/api/farm-node/{farm}/report",params="watering")
    public ResponseEntity<WateringExchange.Page> watering(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,
            @RequestBody WateringExchange.Page page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.exchangeWateringHistory(farm,link,page));
    }

    @PostMapping(value="/api/farm-node/{farm}/report",params="activity")
    public ResponseEntity<ActivityReceipt> activity(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,
            @RequestBody Activity report) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.receiveFarmActivity(farm,link,report));
    }

    @PostMapping(value="/api/farm-node/{farm}/report", params={"!home-login","!observations","!zigbee-catalog","!device-commands","!device-result","!handoff","!watering","!activity"})
    public Receipt report(@PathVariable int farm, @RequestHeader(value="X-Farm-Link",required=false) String link, @RequestBody Report report) {
        return automation.receiveFarmReport(farm,link,report);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/import")
    public Status importPairing(@PathVariable int farm, @AuthenticationPrincipal AuthenticatedUser user, @RequestBody Pairing p) {
        return automation.importFarmPairing(farm,user,p);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/freeze")
    public Status freeze(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser user) {
        return automation.freezeFarm(farm,user);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/abort")
    public Status abort(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser owner) { return automation.abortFarmHandover(farm,owner); }
    @PostMapping("/api/automation/farms/{farm}/execution/recover")
    public Status recover(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser user,@RequestBody Recovery request) {
        return automation.recoverFarm(farm,user,request);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/checkpoint")
    public Status seal(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser user,@RequestBody Transition receipt) {
        return automation.sealFarm(farm,user,receipt);
    }
    @PostMapping("/api/farm-node/{farm}/grant")
    public Receipt grant(@PathVariable int farm,@RequestHeader(value="X-Farm-Link",required=false) String link,@RequestBody Transition receipt) {
        return automation.grantFarm(farm,link,receipt);
    }
    @PostMapping(value="/api/farm-node/{farm}/report",params="handoff")
    public HandoffReceipt handoff(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestBody HandoffRequest request) {
        return automation.coordinateFarmHandoff(farm,link,request);
    }
    @PostMapping("/api/farm-node/{farm}/standby")
    public StandbyReceipt standby(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestBody StandbyRequest request) {
        return automation.standby(farm,link,request);
    }
    @PostMapping("/api/farm-node/{farm}/claim")
    public Receipt claim(@PathVariable int farm,@RequestHeader(value="X-Farm-Link",required=false) String link,@RequestBody Transition change) {
        return automation.claimRemoteChange(farm,link,change);
    }
    @PostMapping(value="/api/farm-node/{farm}/report",params={"observations","!home-login","!zigbee-catalog"})
    public ResponseEntity<ObservationReceipt> observations(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,
            @RequestBody Observations payload) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(automation.acceptFarmReadings(farm,link,payload));
    }

    @PostMapping(value="/api/farm-node/{farm}/report",params="device-commands")
    public DeviceBatch deviceCommands(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestBody DevicePoll request) {
        return automation.pollDeviceCommands(farm,link,request);
    }
    @PostMapping(value="/api/farm-node/{farm}/report",params="device-result")
    public boolean deviceResult(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestBody DeviceAck ack) {
        automation.confirmDeviceCommand(farm,link,ack);
        return true;
    }
    @PostMapping(value="/api/farm-node/{farm}/report",params={"zigbee-catalog","!home-login","!observations"})
    public boolean coordinatorInventory(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,
            @RequestBody InventoryPage page) {
        return automation.acceptCoordinatorInventory(farm,link,page);
    }

    @PostMapping("/api/farm-node/{farm}/settings")
    public SettingsReceipt settings(@PathVariable int farm,@RequestHeader(value="X-Farm-Link",required=false) String link,@RequestBody SettingsExchange payload) {
        return automation.exchangeFarmSettings(farm,link,payload);
    }
    @GetMapping("/api/automation/farms/{farm}/execution/conflicts")
    public com.fasterxml.jackson.databind.node.ObjectNode conflicts(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser user) {
        return automation.farmConflicts(farm,user);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/resolve")
    public com.fasterxml.jackson.databind.node.ObjectNode resolve(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser user,@RequestBody Resolution decision) {
        return automation.resolveFarmConflict(farm,user,decision);
    }
}
