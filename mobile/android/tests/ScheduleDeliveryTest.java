package com.christorng.androidcodextools;

public final class ScheduleDeliveryTest {
    private static void require(boolean ok,String name){
        if(!ok)throw new AssertionError(name);
    }
    public static void main(String[] args){
        long h=3600000L,a=100*h;
        require(ScheduleDelivery.isDue(a,a,a),"exact");
        require(!ScheduleDelivery.isDue(a,a+5*h,a),"stale alarm/backup");
        require(!ScheduleDelivery.isDue(a,a,a-60_000),"early delivery");
        require(!ScheduleDelivery.isDue(0,a,a),"missing identity");
        require(ScheduleDelivery.nextContinuationIndex(a,3,a+31*60000,a+24*h)==1,"06:31 chooses 11:00 after missed 06:00");
        require(ScheduleDelivery.nextContinuationIndex(a,3,a+6*h,a+24*h)==2,"missed 11:00 chooses 16:00");
        require(ScheduleDelivery.nextContinuationIndex(a,3,a+16*h,a+24*h)==-1,"all past no extra trigger");
        require(ScheduleDelivery.nextContinuationIndex(a,3,a+31*60000,a+8*h)==-1,"don't block independent next anchor");
        // 16:00 request, foreground sample 16:01, verification at 16:03.
        long expected=a+5*h,grace=15000L;
        require(!ScheduleDelivery.stableObservation(a,expected,a+60_000L,expected),"early fixed observation not enough");
        require(ScheduleDelivery.stableObservation(a,expected,a+180_000L,expected+15_000L),"fixed reset confirmed despite intervening polls");
        require(!ScheduleDelivery.stableObservation(a,expected,a+180_000L,expected+180_000L),"sliding placeholder unconfirmed");
        require(!ScheduleDelivery.sameCandidate(expected,expected+60_000L),"idle candidate must restart");
        require(ScheduleDelivery.pendingConfirmed(expected,expected+70_000L,true,a+180_000L),"delayed confirmed reset within expected window");
        require(!ScheduleDelivery.pendingConfirmed(expected,expected,false,a+180_000L),"HTTP completion alone is not confirmation");
        require(!ScheduleDelivery.pendingConfirmed(expected,expected+h,true,a+180_000L),"unrelated window cannot consume continuation");
        require(ScheduleDelivery.nextVerify(expected,a+14*60_000L)==a+15*60_000L,"verification stops at deadline");
        long retry=a+15*60_000L;
        require(ScheduleDelivery.nextChain(a+4*60_000L,a,0,0,retry,grace)==retry,"foreground refresh must not bypass retry");
        require(ScheduleDelivery.nextChain(a+4*60_000L,a,expected,a+6*60_000L,retry,grace)==a+6*60_000L,"GET-only verify before next trigger");
        require(ScheduleDelivery.nextChain(a+6*60_000L,a,expected,0,0,grace)==expected+grace,"confirmed window controls next alarm");
        require(ScheduleDelivery.desktopGrace(true,true,a,0),"desktop gets one grace period");
        require(!ScheduleDelivery.desktopGrace(true,true,a,a),"same fallback alarm must not defer twice");
        require(!ScheduleDelivery.desktopGrace(true,false,a,0),"offline local schedule runs");
        require(!ScheduleDelivery.desktopGrace(false,true,a,0),"disabled sync never delays");
        require(ScheduleDelivery.samplingInterval(true,true,10)==15,"desktop leader reduces mobile wakeups even when armed");
        require(ScheduleDelivery.samplingInterval(false,true,10)==2,"offline armed fallback");
        require(ScheduleDelivery.samplingInterval(false,false,30)==30,"normal configured sample");
        require(ScheduleDelivery.liveFollower(true,"follower",true,true),"any healthy follower, including second phone");
        require(!ScheduleDelivery.liveFollower(true,"leader",true,true),"local leader samples normally");
        require(!ScheduleDelivery.liveFollower(true,"follower",true,false),"expired lease resumes local");
        require(!ScheduleDelivery.liveFollower(true,"follower",false,true),"offline follower resumes local");
        require(!ScheduleDelivery.liveFollower(false,"follower",true,true),"unpaired device runs locally");
        require(ScheduleDelivery.planChanged("off","custom","next_slot","next_slot","[]","[]","{}","{}"),"remote enable must arm a local event");
        require(ScheduleDelivery.planChanged("custom","off","next_slot","next_slot","[]","[]","{}","{}"),"remote disable must cancel local event");
        require(ScheduleDelivery.planChanged("custom","custom","next_slot","next_slot","[6]","[7]","{}","{}"),"changed anchor must replan");
        require(ScheduleDelivery.planChanged("custom","custom","next_slot","skip_today","[6]","[6]","{}","{}"),"changed missed-anchor policy must replan");
        require(ScheduleDelivery.planChanged("custom","custom","next_slot","next_slot","[6]","[6]","{}","{today:7}"),"changed override must replan");
        require(!ScheduleDelivery.planChanged("custom","custom","next_slot","next_slot","[6]","[6]","{}","{}"),"identical plan preserves local due event");
        require(ScheduleDelivery.dueAfterPlanSync(true,1,1,a,a,a),"unchanged plan may use due backup wake");
        require(!ScheduleDelivery.dueAfterPlanSync(true,1,2,a,a,a),"revised plan invalidates even same-time old alarm");
        require(!ScheduleDelivery.dueAfterPlanSync(false,1,2,a,0,a),"disabled imported plan prevents old action");
        require(!ScheduleDelivery.dueAfterPlanSync(true,1,1,a,a+h,a),"replaced due event rejected");
        System.out.println("41 scheduler delivery, sync-plan and delayed-confirmation checks passed");
    }
}
