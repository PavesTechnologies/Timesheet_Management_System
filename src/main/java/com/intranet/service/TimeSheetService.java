package com.intranet.service;

import com.intranet.dto.AddEntryDTO;
import com.intranet.dto.DeleteTimeSheetEntriesRequest;
import com.intranet.dto.TimeSheetEntryCreateDTO;
import com.intranet.dto.TimeSheetUpdateRequest;
import com.intranet.dto.UserProjectDetailsDTO;
import com.intranet.dto.external.ManagerUserMappingDTO;
import com.intranet.dto.external.ProjectTaskView;
import com.intranet.dto.external.ProjectWithUsersDTO;
import com.intranet.dto.external.TaskDTO;
import com.intranet.entity.HolidayExcludeUsers;
import com.intranet.entity.InternalProject;
import com.intranet.entity.TimeSheet;
import com.intranet.entity.TimeSheetEntry;
import com.intranet.entity.TimeSheetOnHolidays;
import com.intranet.entity.WeekInfo;
import com.intranet.repository.HolidayExcludeUsersRepo;
import com.intranet.repository.InternalProjectRepo;
import com.intranet.repository.TimeSheetEntryRepo;
import com.intranet.repository.TimeSheetOnHolidaysRepo;
import com.intranet.repository.TimeSheetRepo;
import com.intranet.repository.WeekInfoRepo;
import com.intranet.repository.WeeklyTimeSheetReviewRepo;
import com.intranet.entity.WeeklyTimeSheetReview;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.WeekFields;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class TimeSheetService {

    private final TimeSheetRepo timeSheetRepository;
    private final WeekInfoRepo weekInfoRepository;
    private final InternalProjectRepo internalProjectRepository;
    private final TimeSheetEntryRepo entryRepository;
    private final HolidayExcludeUsersRepo holidayExcludeUsersRepository;
    private final TimeSheetOnHolidaysRepo timeSheetOnHolidaysRepository;
    private final TimesheetSettingsService timesheetSettingsService;
    private final WeeklyTimeSheetReviewRepo weeklyTimeSheetReviewRepository;

    @Transactional
    public TimeSheet createTimeSheet(Long userId, LocalDate workDate, List<TimeSheetEntryCreateDTO> entriesDTO) {

        // Step 1: check if user has holiday exclusion
        Optional<HolidayExcludeUsers> excluded = holidayExcludeUsersRepository
            .findByUserIdAndHolidayDate(userId, workDate);

        //check if timesheet already exists for user on that date
        Optional<TimeSheet> existingTS = timeSheetRepository.findByUserIdAndWorkDate(userId, workDate);
        if (existingTS.isPresent()) {
          throw new IllegalArgumentException("Timesheet already exists for user on date: " + workDate);
        }

        TimeSheet timeSheet = new TimeSheet();
        timeSheet.setUserId(userId);
        timeSheet.setWorkDate(workDate);
        timeSheet.setCreatedAt(LocalDateTime.now());
        timeSheet.setUpdatedAt(LocalDateTime.now());
        timeSheet.setStatus(TimeSheet.Status.DRAFT);

        WeekInfo weekInfo = findOrCreateWeekInfo(workDate);
        timeSheet.setWeekInfo(weekInfo);

        List<TimeSheetEntry> entries = entriesDTO.stream().map(dto -> {
            TimeSheetEntry entry = new TimeSheetEntry();
            entry.setTimeSheet(timeSheet);
            entry.setProjectId(dto.getProjectId());
            entry.setTaskId(dto.getTaskId());
            entry.setDescription(dto.getDescription());
            entry.setWorkLocation(dto.getWorkLocation());
            entry.setFromTime(dto.getFromTime());
            entry.setToTime(dto.getToTime());
            entry.setOtherDescription(dto.getOtherDescription());
            entry.setBillable(dto.isBillable());

            BigDecimal hours = dto.getHoursWorked();
            if (hours == null) {
                hours = calculateHours(dto.getFromTime(), dto.getToTime());
            }
            entry.setHoursWorked(hours);
            return entry;
        }).collect(Collectors.toList());

        timeSheet.setEntries(entries);
        // Sum from raw fromTime/toTime (correct HH.MM with minute roll-over).
        timeSheet.setHoursWorked(TimeUtil.sumEntryHours(entries));

        timeSheetRepository.save(timeSheet);

        // Step 3: if excluded present → create TimeSheetOnHolidays record
        if (excluded.isPresent()) {
            TimeSheetOnHolidays tsh = new TimeSheetOnHolidays();
            tsh.setTimeSheet(timeSheet);
            tsh.setHolidayExcludeUser(excluded.get());
            tsh.setIsHoliday(true);
            tsh.setHolidayDate(workDate.atStartOfDay());
            tsh.setDescription("Allowed to Submit on Holiday");
            timeSheetOnHolidaysRepository.save(tsh);
        }
        return timeSheet;
    }

    private BigDecimal calculateHours(LocalDateTime from, LocalDateTime to) {
    if (from == null || to == null) return BigDecimal.ZERO;
    if (to.isBefore(from)) throw new IllegalArgumentException("toTime cannot be before fromTime");

    Duration duration = Duration.between(from, to);
    long hours = duration.toHours();
    long minutes = duration.toMinutes() % 60;

    // Format as HH.MM where minutes are two digits
    String hhmm = String.format("%02d.%02d", hours, minutes);
    return new BigDecimal(hhmm);
    }


    /**
     * A day's total must clear the minimum configured for that date. Reads the
     * floor from timesheet_settings via TimesheetSettingsService so this matches
     * what POST /create enforces — it used to be hard-coded at 8h here, which
     * meant changing the setting only moved the create path.
     */
    private void assertMeetsMinimumHours(TimeSheet timeSheet, BigDecimal totalHours) {
        LocalDate workDate = timeSheet.getWorkDate();
        BigDecimal minHours = timesheetSettingsService.getMinHoursFor(workDate);

        if (TimeUtil.hhmmToMinutes(totalHours) < TimeUtil.hhmmToMinutes(minHours)) {
            throw new IllegalArgumentException(String.format(
                    "Total working hours must be at least %s hours for a %s. Current total: %s.",
                    minHours.toPlainString(),
                    TimesheetSettingsService.dayLabel(workDate),
                    totalHours.stripTrailingZeros().toPlainString()));
        }
    }

    private WeekInfo findOrCreateWeekInfo(LocalDate workDate) {
        return weekInfoRepository.findFirstByStartDateLessThanEqualAndEndDateGreaterThanEqualOrderByStartDateDesc(workDate, workDate)
                .orElseGet(() -> createWeekInfo(workDate));
    }

    private WeekInfo createWeekInfo(LocalDate date) {
        LocalDate startOfWeek = date.with(java.time.DayOfWeek.MONDAY);
        LocalDate endOfWeek = date.with(java.time.DayOfWeek.SUNDAY);

        // Clamp to the month, exactly as WeekInfoService.generateWeeksForMonth does.
        // Without this, a Monday that falls on the last day of a month produced a week
        // spilling into the next month, which then overlapped that month's own generated
        // week and made the "which week covers this date?" lookup return two rows.
        LocalDate monthStart = date.withDayOfMonth(1);
        LocalDate monthEnd = date.withDayOfMonth(date.lengthOfMonth());
        LocalDate effectiveStart = startOfWeek.isBefore(monthStart) ? monthStart : startOfWeek;
        LocalDate effectiveEnd = endOfWeek.isAfter(monthEnd) ? monthEnd : endOfWeek;

        WeekInfo weekInfo = new WeekInfo();
        weekInfo.setStartDate(effectiveStart);
        weekInfo.setEndDate(effectiveEnd);
        weekInfo.setWeekNo(effectiveStart.get(WeekFields.ISO.weekOfYear()));
        weekInfo.setYear(effectiveStart.getYear());
        weekInfo.setMonth(effectiveStart.getMonthValue());
        weekInfo.setIncompleteWeek(!effectiveStart.equals(startOfWeek) || !effectiveEnd.equals(endOfWeek));

        return weekInfoRepository.save(weekInfo);
    }


    /** Day or week statuses after which entries can no longer change. Mirrors LOCKED_DAY_STATUSES in the frontend's weekUtils.js. */
    private static final Set<TimeSheet.Status> LOCKED_DAY_STATUSES =
            EnumSet.of(TimeSheet.Status.APPROVED, TimeSheet.Status.PARTIALLY_APPROVED);
    private static final Set<WeeklyTimeSheetReview.Status> LOCKED_WEEK_STATUSES =
            EnumSet.of(WeeklyTimeSheetReview.Status.APPROVED, WeeklyTimeSheetReview.Status.PARTIALLY_APPROVED);

    /**
     * Loads a timesheet the caller is about to change and refuses if they may not.
     *
     * <ul>
     *   <li>Not the caller's own timesheet: 403. Entry edits are self-service only.</li>
     *   <li>Auto-generated (holiday or leave), or the day or its week is APPROVED or
     *       PARTIALLY_APPROVED: 400. SUBMITTED and REJECTED days stay editable, exactly as the
     *       weekly entry screen allows, so a rejected day can be corrected and resubmitted.</li>
     * </ul>
     */
    private TimeSheet loadEditableTimesheet(Long timesheetId, Long currentUserId) {
        TimeSheet timeSheet = timeSheetRepository.findById(timesheetId)
                .orElseThrow(() -> new IllegalArgumentException("No timesheet found with id: " + timesheetId));

        if (currentUserId == null || !Objects.equals(timeSheet.getUserId(), currentUserId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You can only change your own timesheet.");
        }
        if (Boolean.TRUE.equals(timeSheet.getAutoGenerated())) {
            throw new IllegalArgumentException("This day was generated automatically for a holiday or leave and cannot be edited.");
        }
        if (LOCKED_DAY_STATUSES.contains(timeSheet.getStatus())) {
            throw new IllegalArgumentException("Timesheet for " + timeSheet.getWorkDate()
                    + " is already " + timeSheet.getStatus() + " and can no longer be edited.");
        }
        if (timeSheet.getWeekInfo() != null) {
            weeklyTimeSheetReviewRepository
                    .findByUserIdAndWeekInfo_Id(currentUserId, timeSheet.getWeekInfo().getId())
                    .filter(week -> LOCKED_WEEK_STATUSES.contains(week.getStatus()))
                    .ifPresent(week -> {
                        throw new IllegalArgumentException("The week of " + timeSheet.getWorkDate()
                                + " is already " + week.getStatus() + " and can no longer be edited.");
                    });
        }
        return timeSheet;
    }

    @Transactional
    public String addEntriesToTimeSheet(AddEntryDTO addEntryDTO, Long currentUserId) {
        Long timesheetId = addEntryDTO.getTimeSheetId();
        if (timesheetId == null) {
            throw new IllegalArgumentException("timeSheetId is required in the request body");
        }

        TimeSheet timeSheet = loadEditableTimesheet(timesheetId, currentUserId);

        if (addEntryDTO.getEntries() == null || addEntryDTO.getEntries().isEmpty()) {
            throw new IllegalArgumentException("No entries provided to add");
        }

        // 1️⃣ Fetch all existing entries sorted by time
        List<TimeSheetEntry> existingEntries = timeSheetEntryRepository
                .findByTimeSheet_IdOrderByFromTimeAsc(timesheetId);

        List<TimeSheetEntry> newEntries = new ArrayList<>();

        // 2️⃣ Validate and prepare new entries
        for (TimeSheetEntryCreateDTO dto : addEntryDTO.getEntries()) {

            // Validate basic fields
            if (dto.getFromTime() == null || dto.getToTime() == null || !dto.getToTime().isAfter(dto.getFromTime())) {
                throw new IllegalArgumentException(String.format(
                        "Invalid time range (%s - %s). 'toTime' must be after 'fromTime'.",
                        dto.getFromTime(), dto.getToTime()));
            }

            // Check against existing entries for overlap/interference
            for (TimeSheetEntry existing : existingEntries) {
                if (dto.getFromTime().isBefore(existing.getToTime()) && dto.getToTime().isAfter(existing.getFromTime())) {
                    throw new IllegalArgumentException("New entry overlaps with existing entry.");
                }
            }

            // Check against other new entries in the same request
            for (TimeSheetEntry other : newEntries) {
                if (dto.getFromTime().isBefore(other.getToTime()) && dto.getToTime().isAfter(other.getFromTime())) {
                    throw new IllegalArgumentException("New entry overlaps with existing entry.");
                }
            }

            // ✅ Passed all validations — prepare new entry
            TimeSheetEntry entry = new TimeSheetEntry();
            entry.setTimeSheet(timeSheet);
            entry.setProjectId(dto.getProjectId());
            entry.setTaskId(dto.getTaskId());
            entry.setDescription(dto.getDescription());
            entry.setWorkLocation(dto.getWorkLocation());
            entry.setFromTime(dto.getFromTime());
            entry.setToTime(dto.getToTime());
            entry.setOtherDescription(dto.getOtherDescription());
            entry.setBillable(dto.isBillable());

            // Auto-calculate hours in HH.MM (consistent with calculateHours used elsewhere)
            entry.setHoursWorked(TimeUtil.calculateHours(dto.getFromTime(), dto.getToTime()));

            newEntries.add(entry);
        }

        // 3️⃣ Add new entries to the timesheet
        timeSheet.getEntries().addAll(newEntries);

        // 4️⃣ Recalculate total hours from raw fromTime/toTime (correct HH.MM)
        BigDecimal totalHours = TimeUtil.sumEntryHours(timeSheet.getEntries());

        // 5️⃣ Validate against the configured daily minimum for this work date.
        assertMeetsMinimumHours(timeSheet, totalHours);

        // 6️⃣ Save everything
        timeSheet.setHoursWorked(totalHours);
        timeSheet.setUpdatedAt(LocalDateTime.now());
        timeSheetRepository.save(timeSheet);

        return "Entries added successfully. Total hours now: " + totalHours.stripTrailingZeros().toPlainString();
    }


    @Transactional
    public String deleteEntries(Long timesheetId, DeleteTimeSheetEntriesRequest request, Long currentUserId) {
    if (request == null || request.getEntryIds() == null || request.getEntryIds().isEmpty()) {
        throw new IllegalArgumentException("entryIds are required");
    }
    TimeSheet timeSheet = loadEditableTimesheet(timesheetId, currentUserId);

    // Filter entries to delete
    List<TimeSheetEntry> entriesToDelete = timeSheet.getEntries().stream()
            .filter(e -> request.getEntryIds().contains(e.getId()))
            .toList();

    if (entriesToDelete.isEmpty()) {
        return "No matching entries found to delete.";
    }

    // Remove entries
    timeSheet.getEntries().removeAll(entriesToDelete);
    entryRepository.deleteAll(entriesToDelete);

    // If all entries deleted, delete the timesheet itself
    if (timeSheet.getEntries().isEmpty()) {
        timeSheetRepository.delete(timeSheet);
        return "All entries deleted. TimeSheet also removed.";
    }

    // ✅ Recalculate total hours from raw fromTime/toTime (correct HH.MM)
    BigDecimal totalHours = TimeUtil.sumEntryHours(timeSheet.getEntries());

    timeSheet.setHoursWorked(totalHours);
    timeSheetRepository.save(timeSheet);

    return "Selected entries deleted. Total hours now: " + totalHours;
    }


    private final RestTemplate restTemplate = new RestTemplate();
    @Value("${pms.api.base-url}")
    private String pmsBaseUrl;

    private HttpEntity<Void> buildEntityWithAuth() {
    ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
    if (attrs == null) {
        return (HttpEntity<Void>) HttpEntity.EMPTY;
    }

    HttpServletRequest request = attrs.getRequest();
    String authHeader = request.getHeader("Authorization");

    HttpHeaders headers = new HttpHeaders();
    if (authHeader != null && !authHeader.isBlank()) {
        headers.set("Authorization", authHeader);
    }

    return new HttpEntity<>(headers);
    }
    
    /**
     * True when PMS reports this project as COMPLETED, i.e. closed for new time entries.
     *
     * <p>Fails <b>open</b>: if PMS cannot be reached, or returns no status, the project stays
     * selectable. Hiding a project on a failed lookup would silently block someone from
     * logging any time at all, which is far worse than allowing an entry on a project that
     * happens to have just closed.
     *
     * <p>Only ever called for PMS project ids. Internal activities carry synthetic ids
     * (negative or zero) and are skipped outright.
     */
    private boolean isCompletedInPms(Long projectId) {
        if (projectId == null || projectId <= 0) {
            return false;
        }
        try {
            String url = String.format("%s/projects/%d", pmsBaseUrl, projectId);
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    url, HttpMethod.GET, buildEntityWithAuth(),
                    new ParameterizedTypeReference<Map<String, Object>>() {});

            Map<String, Object> body = response.getBody();
            Object status = body != null ? body.get("status") : null;
            boolean completed = status != null && "COMPLETED".equalsIgnoreCase(status.toString().trim());

            if (completed) {
                log.debug("Project {} is COMPLETED in PMS - excluded from the timesheet picker", projectId);
            }
            return completed;

        } catch (Exception ex) {
            log.warn("PMS status check failed for projectId={}, keeping it selectable. Reason: {}",
                    projectId, ex.getMessage());
            return false;
        }
    }

    public List<ProjectTaskView> getUserTaskView(Long userId) {
        // 🔹 Step 1+2: Try to fetch & group PMS tasks. On ANY failure, fall back to internal-only.
        Map<Long, ProjectTaskView> projectMap = new LinkedHashMap<>();
        try {
            String url = String.format("%s/tasks/user/%d/tasks", pmsBaseUrl, userId);

            ResponseEntity<List<Map<String, Object>>> response =
                    restTemplate.exchange(
                            url,
                            HttpMethod.GET,
                            buildEntityWithAuth(),
                            new ParameterizedTypeReference<List<Map<String, Object>>>() {}
                    );

            List<Map<String, Object>> taskData = response.getBody();
            if (taskData == null) {
                taskData = Collections.emptyList();
            }

            for (Map<String, Object> task : taskData) {
                Long taskId = task.get("id") != null ? ((Number) task.get("id")).longValue() : null;
                String taskName = (String) task.get("title");
                String description = (String) task.get("description");

                Map<String, Object> projectObj = (Map<String, Object>) task.get("project");
                Long projectId = null;
                final String projectName;

                if (projectObj != null) {
                    Object idObj = projectObj.get("id");
                    if (idObj instanceof Number) {
                        projectId = ((Number) idObj).longValue();
                    }
                    projectName = (String) projectObj.get("name");
                } else {
                    projectName = null;
                }

                String startTime = task.get("startDate") != null ? task.get("startDate").toString() : null;
                String endTime = task.get("endDate") != null ? task.get("endDate").toString() : null;
                boolean isBillable = task.get("billable") != null && (Boolean) task.get("billable");

                TaskDTO taskDTO = new TaskDTO(taskId, taskName, description, startTime, endTime, isBillable);

                if (projectId != null) {
                    projectMap
                        .computeIfAbsent(projectId, pid -> new ProjectTaskView(pid, projectName, new ArrayList<>()))
                        .getTasks()
                        .add(taskDTO);
                }
            }
        } catch (Exception ex) {
            log.warn("PMS task fetch failed for userId={}, returning internal projects only. Reason: {}",
                    userId, ex.getMessage());
        }

        // 🔹 Step 2.1: Drop projects PMS has closed — a COMPLETED project must not
        // accept new time. Checked once per distinct project (projectMap is keyed by id),
        // never per task. Internal activities are added in Step 3 below and are never
        // PMS-managed, so they are untouched by this.
        projectMap.keySet().removeIf(this::isCompletedInPms);

        // 🔹 Step 3: Fetch Internal Projects from DB
        List<InternalProject> internalProjects = internalProjectRepository.findAll();
        Map<Long, ProjectTaskView> internalMap = new LinkedHashMap<>();

        for (InternalProject ip : internalProjects) {
            Long projectId = ip.getProjectId() != null ? ip.getProjectId().longValue() : null;
            Long taskId = ip.getTaskId() != null ? ip.getTaskId().longValue() : null;

            internalMap
                .computeIfAbsent(projectId != null ? projectId : 0L,
                        pid -> new ProjectTaskView(pid, ip.getProjectName(), new ArrayList<>()))
                .getTasks()
                .add(new TaskDTO(
                        taskId,
                        ip.getTaskName(),
                        null, // description
                        null, // startTime
                        null,  // endTime
                        ip.isBillable() // isBillable
                ));
        }

        // 🔹 Step 4: Combine External (PMS) and Internal project-task data
        List<ProjectTaskView> combinedList = new ArrayList<>(projectMap.values());
        combinedList.addAll(internalMap.values());

        return combinedList;
        }
    
    public List<ManagerUserMappingDTO> getUsersAssignedToManagers(Long userId) {

    String url = String.format("%s/projects/member/%d", pmsBaseUrl, userId);
     // ✅ Use helper method to build HttpEntity with Authorization
    HttpEntity<Void> entity = buildEntityWithAuth();

    // Use exchange instead of getForEntity to pass headers
    ResponseEntity<List> response = restTemplate.exchange(
            url,
            HttpMethod.GET,
            entity,
            List.class
    );

        if (response.getBody() == null) {
            return Collections.emptyList();
        }
        
        // Only keep projects where given user is a member
        List<Map<String, Object>> filteredProjects =
                ((List<Map<String, Object>>) response.getBody())
                        .stream()
                        .filter(p -> {
                            List<Map<String, Object>> members =
                                    (List<Map<String, Object>>) p.get("members");

                            if (members == null) {
                                return false;
                            }

                            return members.stream()
                                    .anyMatch(m -> m != null
                                            && m.get("id") instanceof Number n
                                            && Objects.equals(n.longValue(), userId));
                        })
                        .toList();

        // Group by manager
        Map<Long, List<Map<String, Object>>> projectsByManager = filteredProjects.stream()
                .collect(Collectors.groupingBy(
                        p -> ((Number) ((Map<String, Object>) p.get("owner")).get("id")).longValue()
                ));

        // Build DTO
        return projectsByManager.entrySet().stream()
                .map(entry -> {
                    Long managerId = entry.getKey();
                    String managerName = (String) ((Map<String, Object>) entry.getValue().get(0).get("owner")).get("name");

                    List<ProjectWithUsersDTO> projects = entry.getValue().stream()
                            .map(p -> {
                                Long projectId = ((Number) p.get("id")).longValue();
                                String projectName = (String) p.get("name");

                                // Only this user in "users"
                                // List<UserSDTO> users = List.of(new UserSDTO(userId, "Ajay default"));

                                return new ProjectWithUsersDTO(projectId, projectName);
                            })
                            .toList();

                    return new ManagerUserMappingDTO(managerId, managerName, projects);
                })
                .toList();
    }

    public List<ProjectTaskView> getUserTaskViewM() {
        // 1️⃣ Fetch from PMS
        String url = String.format("%s/projects/projects-tasks", pmsBaseUrl);
        ResponseEntity<List<Map<String, Object>>> response = restTemplate.exchange(
                url,
                HttpMethod.GET,
                buildEntityWithAuth(),
                new ParameterizedTypeReference<>() {}
        );

        List<Map<String, Object>> pmsData = response.getBody();
        if (pmsData == null) pmsData = new ArrayList<>();

        // 2️⃣ Fetch from internal DB
        List<InternalProject> internalProjects = internalProjectRepository.findAll();

        // 3️⃣ Convert PMS projects into DTOs
        Map<Long, ProjectTaskView> mergedProjects = new LinkedHashMap<>();

        for (Map<String, Object> p : pmsData) {
            Long projectId = ((Number) p.get("projectId")).longValue();
            final String[] projectNameHolder = new String[] { (String) p.get("projectName") };

            List<Map<String, Object>> taskList = (List<Map<String, Object>>) p.get("tasks");

            List<TaskDTO> tasks = taskList.stream().map(t -> {
                Long taskId = ((Number) t.get("taskId")).longValue();
                final String[] taskNameHolder = new String[] { (String) t.get("taskName") };
                Boolean isBillable = t.get("isBillable") != null && (Boolean) t.get("isBillable");

                return new TaskDTO(taskId, taskNameHolder[0], null, null, null, isBillable);
            }).collect(Collectors.toList());

            // Override project name if found internally
            internalProjects.stream()
                    .filter(ip -> ip.getProjectId().equals(projectId.intValue()))
                    .findFirst()
                    .ifPresent(ip -> {
                        if (ip.getProjectName() != null) projectNameHolder[0] = ip.getProjectName();
                    });

            mergedProjects.put(projectId, new ProjectTaskView(projectId, projectNameHolder[0], tasks));
        }

        // 4️⃣ Add internal-only projects (not present in PMS)
        Map<Integer, List<InternalProject>> groupedInternal =
                internalProjects.stream().collect(Collectors.groupingBy(InternalProject::getProjectId));

        for (Map.Entry<Integer, List<InternalProject>> entry : groupedInternal.entrySet()) {
            Long internalProjId = entry.getKey().longValue();
            if (!mergedProjects.containsKey(internalProjId)) {
                List<TaskDTO> tasks = entry.getValue().stream()
                        .map(ip -> new TaskDTO(
                                ip.getTaskId().longValue(),
                                ip.getTaskName(),
                                null, null, null, ip.isBillable()))
                        .collect(Collectors.toList());

                InternalProject first = entry.getValue().get(0);
                mergedProjects.put(internalProjId, new ProjectTaskView(
                        internalProjId,
                        first.getProjectName(),
                        tasks
                ));
            }
        }

        // 5️⃣ Return combined sorted list
        return new ArrayList<>(mergedProjects.values());
    }

    @Autowired
    private TimeSheetEntryRepo timeSheetEntryRepository;

    @Transactional
        public String updateEntries(Long timesheetId, TimeSheetUpdateRequest request, Long currentUserId) {

        if (request == null || request.getEntries() == null || request.getEntries().isEmpty()) {
            throw new IllegalArgumentException("No entries provided to update");
        }

        // 1️⃣ Fetch the timesheet; must be the caller's own and still editable
        TimeSheet timeSheet = loadEditableTimesheet(timesheetId, currentUserId);

        // 2️⃣ Fetch all entries of this timesheet (sorted chronologically)
        List<TimeSheetEntry> allEntries = timeSheetEntryRepository
                .findByTimeSheet_IdOrderByFromTimeAsc(timesheetId);

        BigDecimal totalHours = BigDecimal.ZERO;

        // 3️⃣ Process each entry update request
        for (TimeSheetUpdateRequest.EntryUpdateDto dto : request.getEntries()) {

            // Only entries of THIS timesheet: a bare findById would let an id from someone else's day through.
            TimeSheetEntry entry = allEntries.stream()
                    .filter(e -> e.getId().equals(dto.getId()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Entry " + dto.getId() + " does not belong to timesheet " + timesheetId));

            LocalDateTime newFrom = dto.getFromTime() != null ? dto.getFromTime() : entry.getFromTime();
            LocalDateTime newTo = dto.getToTime() != null ? dto.getToTime() : entry.getToTime();

            // Basic time sanity check
            if (newFrom == null || newTo == null || !newTo.isAfter(newFrom)) {
                throw new IllegalArgumentException("Invalid time range: 'toTime' must be after 'fromTime'.");
            }

            // 4️⃣ Identify previous and next entries (excluding current)
            TimeSheetEntry previous = null;
            TimeSheetEntry next = null;

            for (int i = 0; i < allEntries.size(); i++) {
                TimeSheetEntry current = allEntries.get(i);
                if (current.getId().equals(entry.getId())) {
                    if (i > 0) previous = allEntries.get(i - 1);
                    if (i < allEntries.size() - 1) next = allEntries.get(i + 1);
                    break;
                }
            }

            // 5️⃣ Validate “no interference” rule
            if (previous != null && newFrom.isBefore(previous.getToTime())) {
                throw new IllegalArgumentException("New start time overlaps or cuts into previous entry ending.");
            }

            if (next != null && newTo.isAfter(next.getFromTime())) {
                throw new IllegalArgumentException("New end time overlaps or cuts into next entry starting.");
            }

            // ✅ 6️⃣ Apply updates
            if (dto.getProjectId() != null) entry.setProjectId(dto.getProjectId());
            if (dto.getTaskId() != null) entry.setTaskId(dto.getTaskId());
            if (dto.getDescription() != null) entry.setDescription(dto.getDescription());
            if (dto.getWorkLocation() != null) entry.setWorkLocation(dto.getWorkLocation());
            entry.setFromTime(newFrom);
            entry.setToTime(newTo);
            if (dto.getOtherDescription() != null) entry.setOtherDescription(dto.getOtherDescription());

            // ✅ 7️⃣ Calculate hours automatically in HH.MM
            entry.setHoursWorked(TimeUtil.calculateHours(newFrom, newTo));

            timeSheetEntryRepository.save(entry);
        }

        // 8️⃣ Recalculate total hours from raw fromTime/toTime (correct HH.MM)
        totalHours = TimeUtil.sumEntryHours(timeSheet.getEntries());

        // 9️⃣ Validate against the configured daily minimum for this work date.
        assertMeetsMinimumHours(timeSheet, totalHours);

        // 9️⃣ Update the timesheet summary
        timeSheet.setHoursWorked(totalHours);
        timeSheet.setUpdatedAt(LocalDateTime.now());
        timeSheetRepository.save(timeSheet);

        return "Entries updated successfully. Total hours now: " + totalHours.stripTrailingZeros().toPlainString();
    }

    public List<UserProjectDetailsDTO> getUserProjectDetailsWithHours(Long userId) {
        // Get all timesheets for the user
        List<TimeSheet> timeSheets = timeSheetRepository.findByUserId(userId);
        
        if (timeSheets.isEmpty()) {
            return Collections.emptyList();
        }

        // Group entries by project ID
        Map<Long, List<TimeSheetEntry>> entriesByProject = timeSheets.stream()
                .flatMap(ts -> ts.getEntries().stream())
                .filter(entry -> entry.getProjectId() != null)
                .collect(Collectors.groupingBy(TimeSheetEntry::getProjectId));

        List<UserProjectDetailsDTO> result = new ArrayList<>();

        for (Map.Entry<Long, List<TimeSheetEntry>> entry : entriesByProject.entrySet()) {
            Long projectId = entry.getKey();
            List<TimeSheetEntry> projectEntries = entry.getValue();

            // Calculate billable and non-billable hours
            BigDecimal billableHours = projectEntries.stream()
                    .filter(TimeSheetEntry::isBillable)
                    .map(TimeSheetEntry::getHoursWorked)
                    .filter(Objects::nonNull)
                    .reduce(BigDecimal.ZERO, TimeUtil::addHours);

            BigDecimal nonBillableHours = projectEntries.stream()
                    .filter(e -> !e.isBillable())
                    .map(TimeSheetEntry::getHoursWorked)
                    .filter(Objects::nonNull)
                    .reduce(BigDecimal.ZERO, TimeUtil::addHours);

            BigDecimal totalHours = TimeUtil.addHours(billableHours, nonBillableHours);

            // Calculate utilization percentage (billable hours / total hours * 100)
            Double utilizationPercentage = totalHours.compareTo(BigDecimal.ZERO) > 0 
                    ? TimeUtil.percentOfHoursScaled(billableHours, totalHours)
                              .doubleValue()
                    : 0.0;

            // Get project name
            String projectName = getProjectName(projectId);

            UserProjectDetailsDTO dto = new UserProjectDetailsDTO();
            dto.setProjectId(projectId);
            dto.setProjectName(projectName);
            dto.setBillableHours(billableHours);
            dto.setNonBillableHours(nonBillableHours);
            dto.setTotalHours(totalHours);
            dto.setUtilizationPercentage(utilizationPercentage);

            result.add(dto);
        }

        return result;
    }

    private String getProjectName(Long projectId) {
        // First try to get from internal projects
        if (projectId != null) {
            List<InternalProject> internalProjects = internalProjectRepository.findByProjectId(projectId.intValue());
            if (!internalProjects.isEmpty()) {
                // Return the first project name found (or you could implement logic to choose the most appropriate one)
                return internalProjects.get(0).getProjectName();
            }
        }

        // If not found in internal projects, could call PMS API or return default
        // For now, return a default name
        return "Project " + projectId;
    }



    
}


