package ru.growerhub.backend.api;

import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.device.DeviceFacade;
import ru.growerhub.backend.device.contract.DeviceBrokerProfile;

@RestController
public class DeviceBrokerProfileController {
    private final DeviceFacade devices;
    public DeviceBrokerProfileController(DeviceFacade devices) { this.devices=devices; }
    public record Prepare(String mode) {}
    @PostMapping("/api/device/{device}/local-profile/prepare")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void prepare(@PathVariable String device,@AuthenticationPrincipal AuthenticatedUser owner,@RequestBody Prepare request) {
        devices.prepareLocalProfile(device,owner,request.mode());
    }
    @GetMapping("/api/device/{device}/local-profile")
    public ResponseEntity<byte[]> download(@PathVariable String device,@AuthenticationPrincipal AuthenticatedUser owner) {
        var body=devices.localProfile(device,owner);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(device+".json").build().toString()).body(body);
    }
    @PostMapping("/api/device/{device}/local-profile")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void send(@PathVariable String device,@AuthenticationPrincipal AuthenticatedUser owner,@RequestBody DeviceBrokerProfile p) {
        devices.enrollLocalBroker(device,owner,p);
    }
}
