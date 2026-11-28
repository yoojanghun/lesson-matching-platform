package com.lessonmatchingplatform.lesson_matching_platform.lesson.facade;

import com.lessonmatchingplatform.lesson_matching_platform.lesson.dto.request.LessonMatchingRequest;
import com.lessonmatchingplatform.lesson_matching_platform.lesson.service.LessonMatchingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@RequiredArgsConstructor
@Component
public class MatchingLockFacade {

    private final RedissonClient redissonClient;
    private final LessonMatchingService lessonMatchingService;

    public Long lessonMatchingWithLock(Long studentId, Long tutorId, LessonMatchingRequest request) {
        String lockKey = "lock:matching:" + studentId + ":" + tutorId;
        RLock lock = null;
        boolean acquired = false;

        try {
            // 1차 방어선: Redis 분산 락 (Fast-Fail, waitTime 0초)
            lock = redissonClient.getLock(lockKey);
            acquired = lock.tryLock(0, 5, TimeUnit.SECONDS);

            if (!acquired) {
                log.warn("매칭 락 획득 실패 (Fast-Fail) - lockKey: {}", lockKey);
                throw new IllegalStateException("현재 매칭 요청을 처리 중입니다. 잠시 후 다시 시도해 주세요.");
            }

            // DB 트랜잭션 실행 (커밋 완료 후 finally에서 락 해제 보장)
            return lessonMatchingService.lessonMatching(studentId, tutorId, request);

        } catch (IllegalStateException e) {
            // 중복 요청 락 미획득으로 인한 Fast-Fail 거절은 그대로 전파
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("매칭 처리 중 인터럽트가 발생했습니다.", e);
        } catch (Exception e) {
            // Redis 인프라 장애 시 Fail-Open 정책 적용
            // Redis가 다운되더라도 2차 방어선(DB 조건부 Unique 제약조건)이 존재하므로 DB로 요청을 우회하여 가용성 유지
            log.error("[Fail-Open] Redis 분산 락 인프라 장애 발생 (lockKey: {}). 2차 방어선(DB Unique)으로 우회 진행합니다.", lockKey, e);
            return lessonMatchingService.lessonMatching(studentId, tutorId, request);
        } finally {
            if (acquired && lock != null && lock.isHeldByCurrentThread()) {
                try {
                    lock.unlock();
                } catch (Exception e) {
                    log.error("Redis 락 해제 중 오류 발생 (lockKey: {})", lockKey, e);
                }
            }
        }
    }
}
