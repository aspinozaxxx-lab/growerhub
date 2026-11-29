package ru.growerhub.backend.api;

import java.util.UUID;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.common.contract.AuthenticatedUser;

@RestController
public class FarmReleaseController {
    private final AutomationFacade farms;
    public FarmReleaseController(AutomationFacade farms) { this.farms=farms; }
    public record Update(String release) {}
    @GetMapping("/api/farm-node/{farm}/release/{file}")
    public ResponseEntity<FileSystemResource> download(@PathVariable int farm,@PathVariable String file,
            @RequestHeader("X-Farm-Link") String token,@RequestHeader("X-Farm-Generation") UUID generation) {
        var resource=new FileSystemResource(farms.farmReleaseFile(farm,token,generation,file));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(file.endsWith(".json")?MediaType.APPLICATION_JSON:MediaType.APPLICATION_OCTET_STREAM).body(resource);
    }
    @GetMapping("/api/automation/farms/{farm}/execution/software")
    public ObjectNode status(@PathVariable int farm,@AuthenticationPrincipal AuthenticatedUser owner) {
        return farms.localSoftware(farm,owner,null,null);
    }
    @PostMapping("/api/automation/farms/{farm}/execution/software/{action}")
    public ObjectNode update(@PathVariable int farm,@PathVariable String action,@AuthenticationPrincipal AuthenticatedUser owner,@RequestBody Update request) {
        return farms.localSoftware(farm,owner,action,request.release());
    }
}
