package com.hamonsoft.netismaker.workrecord;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 직접 작업 기록 설정. yml의 app.work-record.* — 기본은 꺼짐.
 *
 * @param completionJobEnabled 끝난 카드를 가르는 회차를 도는가. 기록이 꺼져 있으면 이것과 상관없이 돌지 않는다
 */
@ConfigurationProperties("app.work-record")
public record WorkRecordProperties(@DefaultValue("false") boolean enabled,
                                   @DefaultValue("true") boolean completionJobEnabled) {
}
