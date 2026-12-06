package ru.growerhub.backend.device.contract;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

public record DeviceBrokerProfile(int v, @JsonProperty("device_id") String deviceId,String mode,String host,int port,String password,String ca,long revision) {
    @Override public String toString() { return "DeviceBrokerProfile[device="+deviceId+", mode="+mode+"]"; }
    public interface Sender {
        void enroll(String deviceId, Map<String,Object> profile);
        void policy(String deviceId,String mode,long revision,String correlation);
    }
}
