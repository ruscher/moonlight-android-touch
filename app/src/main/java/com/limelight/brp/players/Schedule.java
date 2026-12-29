package com.limelight.brp.players;

/** Runs something later, on the thread of the session; tests move its clock by hand. */
interface Schedule {
    interface Timer {
        void cancel();
    }

    Timer later(double seconds, Runnable work);
}
