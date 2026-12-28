package com.hamonsoft.netismaker.workrecord;

import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 심포니가 만든 작업 브랜치의 이름에서 작업 번호를 읽는다. */
public final class BranchTasks {

    /** 앞에 다른 경로가 붙을 수 있고, 번호 뒤에는 {@code -}로만 이어진다. 열여덟 자리까지는 long에 들어간다. */
    private static final Pattern TASK_BRANCH = Pattern.compile("(?:^|/)netismaker/task-(\\d{1,18})(?:-.*)?$");

    private BranchTasks() {}

    public static OptionalLong taskIdOf(String branch) {
        Matcher m = TASK_BRANCH.matcher(branch);
        return m.find() ? OptionalLong.of(Long.parseLong(m.group(1))) : OptionalLong.empty();
    }
}
