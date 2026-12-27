package ru.growerhub.backend.journal;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.journal.contract.JournalEntry;
import ru.growerhub.backend.journal.engine.JournalService;
import ru.growerhub.backend.journal.jpa.PlantJournalEntryEntity;
import ru.growerhub.backend.journal.jpa.PlantJournalEntryRepository;
import ru.growerhub.backend.journal.jpa.PlantJournalPhotoEntity;
import ru.growerhub.backend.journal.jpa.PlantJournalPhotoRepository;
import ru.growerhub.backend.journal.jpa.PlantJournalWateringDetailsEntity;
import ru.growerhub.backend.journal.jpa.PlantJournalWateringDetailsRepository;
import ru.growerhub.backend.journal.contract.JournalPhoto;
import ru.growerhub.backend.journal.contract.JournalPhotoData;
import ru.growerhub.backend.journal.contract.JournalWateringDetails;
import ru.growerhub.backend.journal.contract.JournalWateringInfo;
import ru.growerhub.backend.plant.PlantFacade;
import ru.growerhub.backend.plant.contract.PlantInfo;
import ru.growerhub.backend.user.UserFacade;

@Service
public class JournalFacade {
    private static final Set<String> JOURNAL_TYPES = Set.of(
            "watering",
            "feeding",
            "harvest",
            "note",
            "photo",
            "other"
    );

    private final PlantJournalEntryRepository entryRepository;
    private final PlantJournalPhotoRepository photoRepository;
    private final PlantJournalWateringDetailsRepository wateringDetailsRepository;
    private final JournalService journalService;
    private final PlantFacade plantFacade;
    private final UserFacade userFacade;
    private final ru.growerhub.backend.journal.engine.CareService care;
    private final ru.growerhub.backend.journal.engine.CareReminderService reminders;

    public JournalFacade(
            PlantJournalEntryRepository entryRepository,
            PlantJournalPhotoRepository photoRepository,
            PlantJournalWateringDetailsRepository wateringDetailsRepository,
            JournalService journalService,
            @Lazy PlantFacade plantFacade,
            @Lazy UserFacade userFacade,
            ru.growerhub.backend.journal.engine.CareService care,
            ru.growerhub.backend.journal.engine.CareReminderService reminders
    ) {
        this.entryRepository = entryRepository;
        this.photoRepository = photoRepository;
        this.wateringDetailsRepository = wateringDetailsRepository;
        this.journalService = journalService;
        this.plantFacade = plantFacade;
        this.userFacade = userFacade;
        this.care = care; this.reminders = reminders;
    }

    @Transactional(readOnly = true)
    public ru.growerhub.backend.journal.contract.CareData.Page searchCare(AuthenticatedUser user, Integer plantId,
            String query, String action, LocalDateTime from, LocalDateTime until, int page) {
        return care.search(user, plantId, query, action, from, until, page);
    }
    @Transactional(readOnly = true)
    public List<ru.growerhub.backend.journal.contract.CareData.Summary> careSummaries(AuthenticatedUser user) {
        return care.summaries(user);
    }
    @Transactional(readOnly = true)
    public ru.growerhub.backend.journal.contract.CareData.Item getCareEntry(Integer entryId, AuthenticatedUser user) {
        var entry = care.requireEntry(entryId, user);
        return care.item(entry, plantFacade.requireOwnedPlantInfo(entry.getPlantId(), user).name());
    }
    @Transactional(readOnly = true)
    public void validateCareEntryUpdate(Integer entryId, AuthenticatedUser user,
            ru.growerhub.backend.journal.contract.CareData.EntryCommand command) { care.validateUpdate(entryId, user, command); }
    @Transactional(readOnly = true)
    public void validateCareEntry(Integer plantId, AuthenticatedUser user,
            ru.growerhub.backend.journal.contract.CareData.EntryCommand command) {
        plantFacade.requireOwnedPlantInfo(plantId, user); care.validate(command);
    }
    @Transactional(readOnly = true)
    public void validateCareReminder(AuthenticatedUser user,
            ru.growerhub.backend.journal.contract.CareData.ReminderCommand command) {
        plantFacade.requireOwnedPlantInfo(command.plantId(), user); reminders.validate(command);
    }
    @Transactional
    public ru.growerhub.backend.journal.contract.CareData.Item createCareEntry(Integer plantId, AuthenticatedUser user,
            ru.growerhub.backend.journal.contract.CareData.EntryCommand command) { return care.create(plantId, user, command); }
    @Transactional
    public ru.growerhub.backend.journal.contract.CareData.Item updateCareEntry(Integer entryId, AuthenticatedUser user,
            ru.growerhub.backend.journal.contract.CareData.EntryCommand command) { return care.update(entryId, user, command); }
    @Transactional
    public void deleteCareEntry(Integer entryId, AuthenticatedUser user) { care.delete(entryId, user); }
    @Transactional
    public JournalPhoto addCarePhoto(Integer entryId, AuthenticatedUser user, byte[] jpeg) { return care.addPhoto(entryId, user, jpeg); }
    @Transactional
    public void deleteCarePhoto(Integer photoId, AuthenticatedUser user) { care.deletePhoto(photoId, user); }

    @Transactional(readOnly = true)
    public List<ru.growerhub.backend.journal.contract.CareData.Reminder> careReminders(AuthenticatedUser user) { return reminders.list(user); }
    @Transactional
    public ru.growerhub.backend.journal.contract.CareData.Reminder saveCareReminder(Integer id, AuthenticatedUser user,
            ru.growerhub.backend.journal.contract.CareData.ReminderCommand command) { return reminders.save(id, user, command); }
    @Transactional
    public void actCareReminder(Integer id, AuthenticatedUser user, String action,
            ru.growerhub.backend.journal.contract.CareData.ReminderAction command) { reminders.act(id, user, action, command); }
    @Transactional
    public void deleteCareReminder(Integer id, AuthenticatedUser user) { reminders.delete(id, user); }

    @Transactional(readOnly = true)
    public List<JournalEntry> listEntries(Integer plantId, AuthenticatedUser user) {
        plantFacade.requireOwnedPlantInfo(plantId, user);
        List<PlantJournalEntryEntity> entries =
                entryRepository.findAllByPlantIdOrderByEventAtDesc(plantId);
        List<JournalEntry> responses = new ArrayList<>();
        for (PlantJournalEntryEntity entry : entries) {
            responses.add(toJournalEntry(entry));
        }
        return responses;
    }

    /**
     * Vozvrashchaet poslednii poliv dlya rastenija.
     */
    @Transactional(readOnly = true)
    public JournalWateringInfo getLastWatering(Integer plantId, AuthenticatedUser user) {
        plantFacade.requireOwnedPlantInfo(plantId, user);
        PlantJournalEntryEntity entry = entryRepository
                .findTopByPlantIdAndTypeOrderByEventAtDesc(plantId, "watering")
                .orElse(null);
        if (entry == null) {
            return null;
        }
        PlantJournalWateringDetailsEntity details = wateringDetailsRepository
                .findByJournalEntry_Id(entry.getId())
                .orElse(null);
        if (details == null) {
            return null;
        }
        return new JournalWateringInfo(
                details.getWaterVolumeL(),
                details.getDurationS(),
                details.getPh(),
                details.getFertilizersPerLiter(),
                details.getPumpSessionId(),
                details.getMode(),
                details.getCompletionReason(),
                entry.getEventAt()
        );
    }

    @Transactional(readOnly = true)
    public String exportJournal(Integer plantId, String format, String language, AuthenticatedUser user) {
        if (!"md".equals(format)) {
            throw new DomainException("bad_request", "podderzhivaetsya tolko format=md");
        }
        PlantInfo plant = plantFacade.requireOwnedPlantInfo(plantId, user);
        List<PlantJournalEntryEntity> entries =
                entryRepository.findAllByPlantIdOrderByEventAtAsc(plantId);
        ZoneId zone = ZoneId.of(userFacade.getTimezone(user.id()));
        return buildJournalMarkdown(plant, entries, zone, "en".equals(language));
    }

    @Transactional
    public JournalEntry createEntry(
            Integer plantId,
            AuthenticatedUser user,
            String type,
            String text,
            LocalDateTime eventAt,
            List<String> photoUrls
    ) {
        validateJournalType(type);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime resolvedEventAt = eventAt != null ? eventAt : now;
        plantFacade.requireOwnedPlantInfo(plantId, user);
        PlantJournalEntryEntity entry = journalService.createEntry(
                plantId,
                user.id(),
                type,
                text,
                resolvedEventAt,
                photoUrls
        );
        return toJournalEntry(entry);
    }

    @Transactional
    public JournalEntry updateEntry(
            Integer plantId,
            Integer entryId,
            AuthenticatedUser user,
            String type,
            String text
    ) {
        plantFacade.requireOwnedPlantInfo(plantId, user);
        PlantJournalEntryEntity entry = entryRepository
                .findByIdAndPlantIdAndUserId(entryId, plantId, user.id())
                .orElse(null);
        if (entry == null) {
            throw new DomainException("not_found", "zapis' ne naidena");
        }

        if (type != null) {
            validateJournalType(type);
        }
        if (entry.getWateringDetails() != null) throw new DomainException("conflict", "Запись оборудования доступна только для чтения");
        PlantJournalEntryEntity updated = journalService.updateEntry(entry, type, text);
        return toJournalEntry(updated);
    }

    @Transactional
    public void deleteEntry(Integer plantId, Integer entryId, AuthenticatedUser user) {
        plantFacade.requireOwnedPlantInfo(plantId, user);
        PlantJournalEntryEntity entry = entryRepository
                .findByIdAndPlantIdAndUserId(entryId, plantId, user.id())
                .orElse(null);
        if (entry == null) {
            throw new DomainException("not_found", "zapis' ne naidena");
        }
        if (entry.getWateringDetails() != null) throw new DomainException("conflict", "Историю работы оборудования удалять нельзя");
        entryRepository.delete(entry);
    }

    @Transactional(readOnly = true)
    public JournalPhotoData getPhoto(Integer photoId, AuthenticatedUser user) {
        PlantJournalPhotoEntity photo = photoRepository.findById(photoId).orElse(null);
        if (photo == null) {
            throw new DomainException("not_found", "foto ne naideno ili nedostupno");
        }
        PlantJournalEntryEntity entry = photo.getJournalEntry();
        if (entry == null) {
            throw new DomainException("not_found", "foto ne naideno ili nedostupno");
        }
        try {
            plantFacade.requireOwnedPlantInfo(entry.getPlantId(), user);
        } catch (DomainException ex) {
            throw new DomainException("not_found", "foto ne naideno ili nedostupno");
        }
        byte[] data = photo.getData();
        if (data == null || data.length == 0) {
            throw new DomainException("not_found", "binarnye dannye dlya etogo foto otsutstvuyut");
        }
        String contentType = photo.getContentType() != null ? photo.getContentType() : "application/octet-stream";
        return new JournalPhotoData(data, contentType);
    }

    @Transactional
    public void createWateringEntries(
            List<WateringTarget> targets,
            AuthenticatedUser user,
            LocalDateTime eventAt,
            Double ph,
            String fertilizersPerLiter
    ) {
        if (targets == null || targets.isEmpty()) {
            return;
        }
        List<JournalService.WateringTarget> mapped = new ArrayList<>();
        for (WateringTarget target : targets) {
            try {
                plantFacade.requireOwnedPlantInfo(target.plantId(), user);
            } catch (DomainException ex) {
                continue;
            }
            mapped.add(new JournalService.WateringTarget(target.plantId(), target.durationS(), target.waterVolumeL()));
        }
        journalService.createWateringEntries(mapped, user.id(), eventAt, ph, fertilizersPerLiter);
    }

    @Transactional(readOnly=true)
    public List<DirectWatering> directWaterings(int owner,Set<Integer> plants,java.util.UUID generation,int limit) {
        if (plants.isEmpty()) return List.of();
        return wateringDetailsRepository.pendingDirect(owner,plants,generation,org.springframework.data.domain.PageRequest.of(0,limit))
                .stream().map(d->new DirectWatering(d.getId(),d.getPlantId(),d.getJournalEntry().getEventAt(),
                        d.getDurationS(),d.getWaterVolumeL(),d.getPh(),d.getFertilizersPerLiter())).toList();
    }

    public record DirectWatering(int id,int plant,LocalDateTime at,int seconds,Double volume,Double ph,String fertilizers) {}

    @Transactional
    public void receiveDirectWaterings(int owner,Set<Integer> plants,java.util.UUID generation,
            List<DirectWatering> incoming,List<Integer> confirmed) {
        if (plants.isEmpty()) return;
        if (!confirmed.isEmpty()) for (var d:wateringDetailsRepository.findAllById(confirmed)) {
            var j=d.getJournalEntry();
            if (d.getPumpSessionId()==null && d.getMode()==null && "watering".equals(j.getType()) &&
                    j.getUserId().equals(owner) && j.getPlantId().equals(d.getPlantId()) && plants.contains(d.getPlantId()))
                d.historyGeneration=generation;
        }
        for (var row:incoming) {
            if (!plants.contains(row.plant())) throw new DomainException("forbidden","Проверьте растение полива");
            plantFacade.requireOwnedPlantInfo(row.plant(),new AuthenticatedUser(owner,"user"));
            var existing=wateringDetailsRepository.findFirstByJournalEntry_UserIdAndPlantIdAndJournalEntry_EventAtAndPumpSessionIdIsNullAndModeIsNull(
                    owner,row.plant(),row.at());
            if (existing.isPresent()) {
                existing.get().historyGeneration=generation;
                continue;
            }
            journalService.createWateringEntries(List.of(new JournalService.WateringTarget(row.plant(),row.seconds(),row.volume())),
                    owner,row.at(),row.ph(),row.fertilizers(),generation);
            plantFacade.recordWateringEvent(row.plant(),row.volume(),row.at());
        }
    }

    @Transactional
    public void createSessionWateringEntries(
            List<SessionWateringTarget> targets,
            LocalDateTime eventAt,
            Double ph,
            String fertilizersPerLiter
    ) {
        if (targets == null || targets.isEmpty()) {
            return;
        }
        List<JournalService.SessionWateringTarget> mapped = new ArrayList<>();
        for (SessionWateringTarget target : targets) {
            if (target == null || target.plantId() == null || target.sessionId() == null) {
                continue;
            }
            mapped.add(new JournalService.SessionWateringTarget(
                    target.sessionId(),
                    target.plantId(),
                    target.userId(),
                    target.durationS(),
                    target.waterVolumeL(),
                    target.mode(),
                    target.completionReason(),
                    target.volumeSource()
            ));
        }
        journalService.createSessionWateringEntries(mapped, eventAt, ph, fertilizersPerLiter);
    }

    private JournalEntry toJournalEntry(PlantJournalEntryEntity entry) {
        return journalService.view(entry);
    }

    private String buildJournalMarkdown(
            PlantInfo plant, List<PlantJournalEntryEntity> entries, ZoneId zone, boolean english) {
        LocalDate plantedDate = plant.plantedAt() != null
                ? plant.plantedAt().atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDate()
                : null;
        List<String> lines = new ArrayList<>();
        lines.add(english ? "# Plant journal" : "# Журнал растения");
        lines.add("");
        lines.add((english ? "Name: " : "Название: ") + plant.name());
        lines.add((english ? "Time zone: " : "Часовой пояс: ") + zone.getId());
        lines.add((english ? "Planted: " : "Дата посадки: ") + (plantedDate != null ? plantedDate : "—"));
        if (plantedDate != null) {
            long ageDays = java.time.temporal.ChronoUnit.DAYS.between(plantedDate, LocalDate.now(zone));
            lines.add((english ? "Current age: " : "Текущий возраст: ")
                    + Math.max(ageDays, 0) + (english ? " days" : " дней"));
        }
        lines.add("");

        LocalDate currentDay = null;
        DateTimeFormatter timeFormat = DateTimeFormatter.ofPattern("HH:mm XXX");
        for (PlantJournalEntryEntity entry : entries) {
            ZonedDateTime localEvent = entry.getEventAt().atOffset(ZoneOffset.UTC).atZoneSameInstant(zone);
            LocalDate entryDay = localEvent.toLocalDate();
            if (!entryDay.equals(currentDay)) {
                if (currentDay != null) {
                    lines.add("");
                }
                lines.add("## " + entryDay);
                currentDay = entryDay;
            }
            String timePart = localEvent.format(timeFormat);
            String label = switch (entry.getCareAction() == null ? entry.getType() : entry.getCareAction()) {
                case "watering" -> english ? "Watering" : "Полив";
                case "feeding" -> english ? "Care" : "Уход";
                case "fertilizing" -> english ? "Fertilizing" : "Подкормка";
                case "repotting" -> english ? "Repotting" : "Пересадка";
                case "pruning" -> english ? "Pruning" : "Обрезка";
                case "treatment" -> english ? "Treatment" : "Обработка";
                case "inspection" -> english ? "Inspection" : "Осмотр";
                case "harvest" -> english ? "Harvest" : "Сбор";
                case "photo" -> english ? "Photo" : "Фото";
                default -> english ? "Observation" : "Наблюдение";
            };
            String text = entry.getText() != null ? entry.getText() : "";

            if ("watering".equals(entry.getType())) {
                PlantJournalWateringDetailsEntity details = wateringDetailsRepository
                        .findByJournalEntry_Id(entry.getId())
                        .orElse(null);
                String detailsText = buildWateringText(details, english);
                if (!detailsText.isEmpty()) {
                    text = detailsText + (text.isEmpty() ? "" : "; " + text);
                }
            }

            String textSuffix = text.isEmpty() ? "" : ": " + text;
            lines.add("- " + timePart + " " + label + textSuffix);
        }

        String payload = String.join("\n", lines).trim();
        return payload + "\n";
    }

    private String buildWateringText(PlantJournalWateringDetailsEntity details, boolean english) {
        if (details == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        String volume = formatNumber(details.getWaterVolumeL(), english);
        if (volume != null) {
            parts.add(volume + (english ? " L" : " л"));
            if ("measured".equals(details.getVolumeSource())) parts.add(english ? "meter report" : "по расходомеру");
            else if ("estimated".equals(details.getVolumeSource())) parts.add(english ? "estimated volume" : "расчётный объём");
        }
        String ph = formatNumber(details.getPh(), english);
        if (ph != null) {
            parts.add("pH: " + ph);
        }
        if (details.getFertilizersPerLiter() != null && !details.getFertilizersPerLiter().isEmpty()) {
            parts.add((english ? "fertilizers: " : "удобрения: ") + details.getFertilizersPerLiter());
        }
        return String.join("; ", parts);
    }

    private String formatNumber(Double value, boolean english) {
        if (value == null) {
            return null;
        }
        String formatted = String.format(Locale.US, "%.2f", value);
        if (formatted.contains(".")) {
            while (formatted.endsWith("0")) {
                formatted = formatted.substring(0, formatted.length() - 1);
            }
            if (formatted.endsWith(".")) {
                formatted = formatted.substring(0, formatted.length() - 1);
            }
        }
        return english ? formatted : formatted.replace(".", ",");
    }

    private void validateJournalType(String type) {
        if (type == null) {
            throw new DomainException("unprocessable", "Field required");
        }
        if (!JOURNAL_TYPES.contains(type)) {
            throw new DomainException("unprocessable", "Input should be 'watering' or 'feeding' or 'harvest' or 'note' or 'photo' or 'other'");
        }
    }

    public record WateringTarget(Integer plantId, int durationS, double waterVolumeL) {
    }

    public record SessionWateringTarget(
            Long sessionId,
            Integer plantId,
            Integer userId,
            int durationS,
            Double waterVolumeL,
            String mode,
            String completionReason,
            String volumeSource
    ) {
        public SessionWateringTarget(Long sessionId, Integer plantId, Integer userId, int durationS,
                Double waterVolumeL, String mode, String completionReason) {
            this(sessionId, plantId, userId, durationS, waterVolumeL, mode, completionReason,
                    waterVolumeL == null ? "unknown" : "estimated");
        }
    }
}
