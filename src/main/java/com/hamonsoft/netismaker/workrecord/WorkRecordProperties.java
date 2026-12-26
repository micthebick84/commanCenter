package com.hamonsoft.netismaker.workrecord;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 직접 작업 기록 설정. yml의 app.work-record.* — 기본은 꺼짐. */
@ConfigurationProperties("app.work-record")
public record WorkRecordProperties(@DefaultValue("false") boolean enabled) {
}
