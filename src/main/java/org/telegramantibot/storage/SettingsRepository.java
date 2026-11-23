package org.telegramantibot.storage;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SettingsRepository extends JpaRepository<ChatSettings, Long> {}
