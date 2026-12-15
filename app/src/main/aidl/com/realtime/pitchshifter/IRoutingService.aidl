package com.realtime.pitchshifter;

interface IRoutingService {
    String startRouting(int appUid, float pitch, float gain, int profile) = 0;
    void setPitch(float pitch) = 1;
    void stopRouting() = 2;
    void setGain(float gain) = 3;
    void setProfile(int profile) = 4;
    void setReverb(boolean enabled, float mix, float lowCut, float highCut) = 5;
    void setReverbAdvanced(float predelay, float decay, float width) = 6;
    boolean isRouting() = 7;
    void destroy() = 16777114;
}
