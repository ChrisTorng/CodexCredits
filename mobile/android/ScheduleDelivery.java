package com.christorng.androidcodextools;

/** Pure scheduling rules so late delivery and duplicate handoffs can be tested
 * without a phone, account, or network.
 */
final class ScheduleDelivery {
    static final long GRACE_MS=15*60_000L;
    static final long FIVE_HOURS_MS=5*60*60_000L;
    static final long VERIFY_DELAY_MS=150_000L;
    static final long VERIFY_TIMEOUT_MS=15*60_000L;
    static final long STABLE_RESET_MS=45_000L;
    // Compare against the first matching observation, not the latest poll.
    // A sliding now+5h placeholder will move beyond STABLE_RESET_MS.
    static boolean sameCandidate(long reset,long nextReset){
        return reset>0&&nextReset>0&&Math.abs(reset-nextReset)<=STABLE_RESET_MS;
    }
    static boolean stableObservation(long firstAt,long candidate,long now,long reset){
        return firstAt>0&&now-firstAt>=120_000L&&reset>now&&sameCandidate(candidate,reset);
    }
    static boolean pendingConfirmed(long expected,long reset,boolean confirmed,long now){
        return expected>0&&confirmed&&reset>now&&Math.abs(reset-expected)<=180_000L;
    }
    static long verifyDeadline(long expected){return expected-FIVE_HOURS_MS+VERIFY_TIMEOUT_MS;}
    static long nextVerify(long expected,long now){
        return Math.max(now+1000L,Math.min(now+VERIFY_DELAY_MS,verifyDeadline(expected)));
    }
    static long nextChain(long after,long chainReset,long activeReset,long verifyAt,long retryAt,long grace){
        if(verifyAt>0)return Math.max(after+1000L,verifyAt);
        long reset=Math.max(chainReset,activeReset);
        if(reset<=0&&retryAt<=0)return Long.MAX_VALUE;
        return Math.max(after+1000L,Math.max(reset>0?reset+grace:0,retryAt));
    }
    static boolean isDue(long expected,long current,long now){
        return expected>0&&Math.abs(current-expected)<=2_000L&&now+2_000L>=expected;
    }
    static int nextContinuationIndex(long anchor,int count,long now,long followingAnchor){
        for(int slot=1;slot<=count;slot++){
            long next=anchor+slot*FIVE_HOURS_MS;
            if(next<now-GRACE_MS)continue;
            if(followingAnchor>0&&next+FIVE_HOURS_MS>followingAnchor+60_000L)break;
            return slot;
        }
        return -1;
    }

    // A valid follower lease can belong to another phone or a desktop.
    // Relay failures or expiry must restore local scheduling.
    static boolean liveFollower(boolean paired,String role,boolean healthy,boolean validLease){
        return paired&&"follower".equals(role)&&healthy&&validLease;
    }
    static boolean planChanged(String oldMode,String newMode,String oldPolicy,String newPolicy,
                               String oldWeekly,String newWeekly,String oldOverrides,String newOverrides){
        return !oldMode.equals(newMode)||!oldPolicy.equals(newPolicy)||
            !oldWeekly.equals(newWeekly)||!oldOverrides.equals(newOverrides);
    }
    static boolean dueAfterPlanSync(boolean enabled,long beforeRevision,long afterRevision,
                                    long expected,long current,long now){
        return enabled&&beforeRevision==afterRevision&&isDue(expected,current,now);
    }
    // Sync is advisory. A live desktop receives one opportunity to execute the
    // same scheduled event; a fallback wake is never postponed a second time.
    static boolean desktopGrace(boolean paired,boolean desktopLive,long event,long deferredEvent){
        return paired&&desktopLive&&event!=deferredEvent;
    }
    static int samplingInterval(boolean desktopLive,boolean armed,int ordinaryMinutes){
        return desktopLive?15:(armed?2:Math.max(10,ordinaryMinutes));
    }
}
