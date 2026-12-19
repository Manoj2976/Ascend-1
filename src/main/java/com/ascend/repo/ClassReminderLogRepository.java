package com.ascend.repo;

import com.ascend.domain.ClassReminderLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;

public interface ClassReminderLogRepository extends JpaRepository<ClassReminderLog, String> {
    void deleteByDayBefore(LocalDate day);
}
