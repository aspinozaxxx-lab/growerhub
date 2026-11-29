package ru.growerhub.backend.firmware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import ru.growerhub.backend.common.config.FirmwareSettings;
import ru.growerhub.backend.common.config.LocalFarmSettings;
import ru.growerhub.backend.common.config.ServerSettings;
import ru.growerhub.backend.device.DeviceFacade;
import ru.growerhub.backend.device.contract.DeviceFirmwareStatus;
import ru.growerhub.backend.firmware.contract.FirmwareUpdateGateway;
import ru.growerhub.backend.firmware.contract.FirmwareVersionInfo;
import ru.growerhub.backend.firmware.engine.FirmwareStorage;

class FirmwareDownloadOriginTest {
    @Test
    void localDashboardUsesThePublicDeviceRelease() {
        var server = new ServerSettings();
        server.setPublicBaseUrl("https://farm.local:8443");
        var storage = mock(FirmwareStorage.class);
        var devices = mock(DeviceFacade.class);
        when(devices.getFirmwareStatus("board")).thenReturn(new DeviceFirmwareStatus(
                "old", "esp32dev", null, null, null, null, null, null, null, true));
        when(storage.latestFirmwareVersion("esp32dev")).thenReturn(
                new FirmwareVersionInfo("new", "esp32dev", 64, "checksum", Instant.EPOCH));
        var firmware = new FirmwareFacade(storage, new FirmwareSettings(), server, new LocalFarmSettings(true, false),
                mock(FirmwareUpdateGateway.class), devices);

        assertEquals("https://growerhub.ru/firmware/new.esp32dev.bin", firmware.checkFirmwareUpdate("board").url());
    }
}
