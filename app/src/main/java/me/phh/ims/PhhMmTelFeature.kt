//SPDX-License-Identifier: GPL-2.0
package me.phh.ims

import android.os.Bundle
import android.os.Looper
import android.os.Message
import android.telephony.Rlog
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.telephony.ims.ImsCallProfile
import android.telephony.ims.ImsCallSessionListener
import android.telephony.ims.ImsReasonInfo
import android.telephony.ims.ImsStreamMediaProfile
import android.telephony.ims.feature.ImsFeature
import android.telephony.ims.stub.ImsCallSessionImplBase
import android.telephony.ims.stub.ImsMultiEndpointImplBase
import android.telephony.ims.stub.ImsRegistrationImplBase.REGISTRATION_TECH_LTE
import android.telephony.ims.stub.ImsSmsImplBase
import android.telephony.ims.stub.ImsUtImplBase
import me.phh.sip.SipHandler
import me.phh.sip.randomBytes
import me.phh.sip.toHex

// frameworks/base/telephony/java/android/telephony/ims/feature/MmTelFeature.java
// We extend it through java once because kotlin cannot override
// changeEnabledCapabilities that has a protected (CapabilityCallbackProxy)
// argument. See this stackoverflow link for why we cannot do it directly:
// https://stackoverflow.com/questions/49284094/inheritance-from-java-class-with-a-public-method-accepting-a-protected-class-in/49287402#49287402
class PhhMmTelFeature(val slotId: Int) : PhhMmTelFeatureProtected(slotId) {
    companion object {
        private const val TAG = "PHH MmTelFeature"
    }

    val imsSms = PhhImsSms(slotId)
    // Listener of the outgoing call in progress, if any
    @Volatile var outgoingListener: ImsCallSessionListener? = null
    @Volatile var outgoingProfile: ImsCallProfile? = null
    @Volatile var outgoingEstablished = false
    // Null until there is a SIM to register with
    @Volatile var sipHandler: SipHandler? = null
    private var simListener: SubscriptionManager.OnSubscriptionsChangedListener? = null

    override fun createCallProfile(callSessionType: Int, callType: Int): ImsCallProfile {
        Rlog.d(TAG, "$slotId createCallProfile $callSessionType $callType")
        // check why not called
        // figure out RilHolder.INSTANCE.getRadios(mSlotId).setImsCfg ? Probably only required
        // if we leave ims to the radio...
        return ImsCallProfile(callSessionType, callType)
    }
    override fun createCallSession(profile: ImsCallProfile): ImsCallSessionImplBase {
        Rlog.d(TAG, "$slotId createCallSession")
        return object: ImsCallSessionImplBase() {
            private val mCallId = randomBytes(12).toHex()
            lateinit var mListener: ImsCallSessionListener
            override fun getCallId(): String {
                return mCallId
            }

            override fun close() {
                Rlog.d(TAG, "Closing call")
            }

            override fun accept(callType: Int, profile: ImsStreamMediaProfile) {
                Rlog.d(TAG, "Accepting call with callType $callType profile $profile")
            }

            override fun isInCall(): Boolean {
                return true
            }

            override fun start(callee: String, profile: ImsCallProfile) {
                Rlog.d(TAG, "Starting call with $callee profile $profile")
                outgoingListener = mListener
                outgoingProfile = profile
                outgoingEstablished = false
                val handler = sipHandler
                if (handler == null || !handler.isRegistered) {
                    outgoingListener = null
                    mListener.callSessionInitiatedFailed(
                        ImsReasonInfo(ImsReasonInfo.CODE_LOCAL_CALL_CS_RETRY_REQUIRED, 0, "Not registered"))
                    return
                }
                handler.call(callee)
            }

            override fun getState(): Int {
                return State.ESTABLISHED
            }

            override fun setListener(listener: ImsCallSessionListener) {
                Rlog.d(TAG, "Setting CallListener to $listener")
                mListener = listener
            }

            override fun reject(reason: Int) {
                Rlog.d(TAG, "Rejecting call with reason $reason")
            }

            override fun sendDtmf(c: Char, result: android.os.Message?) {
                sipHandler?.queueDtmf(c)
                result?.sendToTarget()
            }

            override fun startDtmf(c: Char) {
                sipHandler?.queueDtmf(c)
            }

            override fun stopDtmf() {
            }

            override fun terminate(reason: Int) {
                Rlog.d(TAG, "Terminating call with reason $reason")
                val established = outgoingEstablished
                outgoingListener = null
                sipHandler?.terminateCall()
                // A call that never started is a failed start for the framework,
                // otherwise it keeps it as the pending outgoing call
                if (established)
                    mListener.callSessionTerminated(ImsReasonInfo(ImsReasonInfo.CODE_USER_TERMINATED, 0, "Kikoo"))
                else
                    mListener.callSessionInitiatedFailed(ImsReasonInfo(ImsReasonInfo.CODE_USER_TERMINATED, 0, ""))
            }
        }
    }

    fun getInstance(slotId: Int): PhhMmTelFeature {
        Rlog.d(TAG, "$slotId getInstance")
        return PhhMmTelFeature(slotId)
    }

    override fun getFeatureState(): Int {
        Rlog.d(TAG, "$slotId getFeatureState")
        // always ready for now... Also STATE_INITIALIZING, STATE_UNAVAILABLE
        return ImsFeature.STATE_READY
    }

    override fun getMultiEndpoint(): ImsMultiEndpointImplBase {
        Rlog.d(TAG, "$slotId getMultiEndpoint")
        return ImsMultiEndpointImplBase()
    }

    override fun getSmsImplementation(): ImsSmsImplBase {
        Rlog.d(TAG, "$slotId getSmsImplementation")
        return imsSms
    }

    override fun getUt(): ImsUtImplBase {
        Rlog.d(TAG, "$slotId getUt")
        return ImsUtImplBase()
    }

    override fun onFeatureReady() {
        Rlog.d(TAG, "$slotId onFeatureReady")
        startSip()
    }

    @Volatile private var imsEnabled = true
    fun setImsEnabled(enabled: Boolean) {
        imsEnabled = enabled
        sipHandler?.setEnabled(enabled)
    }

    private fun simReady(imsService: PhhImsService): Boolean {
        val sm = imsService.getSystemService(SubscriptionManager::class.java)
        val tm = imsService.getSystemService(TelephonyManager::class.java)
        return !sm.activeSubscriptionInfoList.isNullOrEmpty() &&
            (tm.simOperator?.length ?: 0) >= 5 && !tm.subscriberId.isNullOrEmpty()
    }

    @Synchronized
    private fun startSip() {
        if (sipHandler != null) return

        val imsService = PhhImsService.Companion.instance!!
        val sm = imsService.getSystemService(SubscriptionManager::class.java)
        if (!simReady(imsService)) {
            if (simListener == null) {
                Rlog.d(TAG, "$slotId no SIM, waiting for one")
                val listener = object : SubscriptionManager.OnSubscriptionsChangedListener(Looper.getMainLooper()) {
                    override fun onSubscriptionsChanged() = startSip()
                }
                simListener = listener
                sm.addOnSubscriptionsChangedListener(listener.handlerExecutor, listener)
            }
            return
        }
        simListener?.let { sm.removeOnSubscriptionsChangedListener(it) }
        simListener = null

        // call onRegistering first then
        // register SIP here and call onRegistered after .. register.
        val handler = SipHandler(imsService)
        handler.imsFailureCallback = { imsService.getRegistration(slotId).onDeregistered(null) }
        handler.imsReadyCallback = {
            imsService.getRegistration(slotId).onRegistered(REGISTRATION_TECH_LTE)
        }
        imsSms.sipHandler = handler
        handler.onSmsReceived = imsSms::onSmsReceived
        handler.onSmsStatusReportReceived = imsSms::onSmsStatusReportReceived

        var callListener: ImsCallSessionListener? = null
        handler.onIncomingCall = { handle: Object, from: String, extras: Map<String, String> -> 
            val callProfile = ImsCallProfile(ImsCallProfile.SERVICE_TYPE_NORMAL, ImsCallProfile.CALL_TYPE_VOICE,
                Bundle(),
                ImsStreamMediaProfile(
                    ImsStreamMediaProfile.AUDIO_QUALITY_EVS_FB,
                    ImsStreamMediaProfile.DIRECTION_SEND_RECEIVE,
                    ImsStreamMediaProfile.VIDEO_QUALITY_NONE,
                    ImsStreamMediaProfile.DIRECTION_INACTIVE,
                    ImsStreamMediaProfile.RTT_MODE_DISABLED,
                ))

            callProfile.setCallExtra(ImsCallProfile.EXTRA_OI, from)
            callProfile.setCallExtra(ImsCallProfile.EXTRA_DISPLAY_TEXT, from)
            // Without OIR/CNAP the presentation reads as unknown, and the call log shows no number
            val presentation = if (from.isEmpty()) ImsCallProfile.OIR_PRESENTATION_UNKNOWN
                else ImsCallProfile.OIR_PRESENTATION_NOT_RESTRICTED
            callProfile.setCallExtraInt(ImsCallProfile.EXTRA_OIR, presentation)
            callProfile.setCallExtraInt(ImsCallProfile.EXTRA_CNAP, presentation)
            notifyIncomingCall(object: ImsCallSessionImplBase() {
                var mState = State.IDLE
                override fun getCallProfile(): ImsCallProfile {
                    return callProfile
                }
                override fun setListener(listener: ImsCallSessionListener) {
                    Rlog.d(TAG, "Setting CallListener to $listener")
                    callListener = listener
                }

                override fun getCallId(): String {
                    return extras["call-id"]!!
                }

                override fun getLocalCallProfile(): ImsCallProfile {
                    return callProfile
                }
                override fun getRemoteCallProfile(): ImsCallProfile {
                    return callProfile
                }
                override fun getProperty(name: String): String {
                    Rlog.d(TAG, "ImsCallSession.getProperty " + name)
                    return ""
                }

                override fun getState(): Int {
                    return mState
                }

                override fun start(callee: String, profile: ImsCallProfile) {
                    Rlog.d(TAG, "Starting call with $callee")
                }

                override fun accept(callType: Int, profile: ImsStreamMediaProfile) {
                    Rlog.d(TAG, "Accepting call with profile $profile")
                    handler.acceptCall()
                    mState = State.ESTABLISHED
                    callListener?.callSessionInitiated(callProfile)
                }

                override fun deflect(deflectNumber: String?) {
                    Rlog.d(TAG, "Deflecting call to $deflectNumber")
                }

                override fun reject(reason: Int) {
                    handler.rejectCall()
                    Rlog.d(TAG, "Rejecting call $reason")
                }

                override fun sendDtmf(c: Char, result: android.os.Message?) {
                    handler.queueDtmf(c)
                    result?.sendToTarget()
                }

                override fun startDtmf(c: Char) {
                    handler.queueDtmf(c)
                }

                override fun stopDtmf() {
                }

                override fun terminate(reason: Int) {
                    handler.terminateCall()
                    Rlog.d(TAG, "Terminating call")
                }

            }, Bundle())
        }
        handler.onOutgoingProgress = {
            Rlog.d(TAG, "Outgoing call progressing")
            outgoingListener?.callSessionProgressing(ImsStreamMediaProfile(
                ImsStreamMediaProfile.AUDIO_QUALITY_AMR, ImsStreamMediaProfile.DIRECTION_SEND_RECEIVE,
                ImsStreamMediaProfile.VIDEO_QUALITY_NONE, ImsStreamMediaProfile.DIRECTION_INVALID,
                ImsStreamMediaProfile.RTT_MODE_DISABLED))
        }
        handler.onOutgoingStarted = {
            Rlog.d(TAG, "Outgoing call started")
            outgoingEstablished = true
            outgoingListener?.callSessionInitiated(outgoingProfile ?: ImsCallProfile())
        }
        handler.onCancelledCall = cancelled@{ param: Object, s: String, map: Map<String, String> ->
            Rlog.d(TAG, "Cancelling call")
            val statusCode = map["statusCode"]?.toInt() ?: -1
            val mo = outgoingListener
            if (mo != null) {
                outgoingListener = null
                if (statusCode >= 300 && !outgoingEstablished) {
                    // So it does when IMS does not work: not registered there any more, no reply,
                    // or an error of the servers. Not once it rang, that would call twice.
                    val imsFailed = statusCode in listOf(403, 408, 500, 503, 504) &&
                        map["progressed"] != "true" && handler.hasCs
                    val reason = if (imsFailed) ImsReasonInfo.CODE_LOCAL_CALL_CS_RETRY_REQUIRED else when (statusCode) {
                        // 380 Alternative Service: the network wants the call on CS (SKT 114...),
                        // the framework dials it again there
                        380 -> ImsReasonInfo.CODE_LOCAL_CALL_CS_RETRY_REQUIRED
                        486, 600 -> ImsReasonInfo.CODE_SIP_BUSY
                        480 -> ImsReasonInfo.CODE_SIP_TEMPRARILY_UNAVAILABLE
                        404, 484 -> ImsReasonInfo.CODE_SIP_NOT_FOUND
                        else -> ImsReasonInfo.CODE_SIP_REQUEST_CANCELLED
                    }
                    mo.callSessionInitiatedFailed(ImsReasonInfo(reason, statusCode, map["statusString"] ?: ""))
                } else {
                    mo.callSessionTerminated(ImsReasonInfo(ImsReasonInfo.CODE_USER_TERMINATED_BY_REMOTE, 0, "Kikoo"))
                }
                return@cancelled
            }
            if (statusCode >= 400) {
                val statusMessage = map["statusString"] ?: "Kikoo"
                callListener?.callSessionTerminated(ImsReasonInfo(ImsReasonInfo.CODE_NETWORK_REJECT, 0, statusMessage))
            } else {
                callListener?.callSessionTerminated(
                    ImsReasonInfo(
                        ImsReasonInfo.CODE_USER_TERMINATED_BY_REMOTE,
                        0,
                        "Kikoo"
                    )
                )
            }
        }

        sipHandler = handler
        handler.setEnabled(imsEnabled)
        imsService.getRegistration(slotId).onRegistering(REGISTRATION_TECH_LTE)
        handler.getVolteNetwork()
    }

    override fun onFeatureRemoved() {
        Rlog.d(TAG, "$slotId onFeatureRemoved")
    }

    // ints are @MmTelCapabilities.MmTelCapability and @ImsRegistrationImplBase.ImsRegistrationTech
    override fun queryCapabilityConfiguration(capability: Int, radioTech: Int): Boolean {
        Rlog.d(TAG, "$slotId queryCapabilityConfiguration $capability $radioTech")
        return capability == MmTelCapabilities.CAPABILITY_TYPE_SMS || capability == MmTelCapabilities.CAPABILITY_TYPE_VOICE
    }

    override fun setUiTtyMode(mode: Int, onCompleteMessage: Message?) {
        Rlog.d(TAG, "$slotId setUiTtyMode $onCompleteMessage")
    }

    override fun shouldProcessCall(numbers: Array<out String>): Int {
        Rlog.d(TAG, "Should process call? ${numbers.toList()}")
        return PROCESS_CALL_IMS
    }
}
