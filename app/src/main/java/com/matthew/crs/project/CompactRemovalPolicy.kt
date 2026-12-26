// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project
internal object CompactRemovalPolicy {
    fun mayAsk(job: ExportJob): Boolean=job.settings.output==ExportOutput.CRAW_COMPACT && job.status=="Completed" &&
        job.sourceDecision=="Pending" && job.compact!=null &&
        // A RAW Lite original is the smaller file and the only exact copy of what was recorded: never offer to delete it.
        job.compact.sourceCodec!=com.matthew.crs.RAW_LITE_CODEC && job.project.assets.size==1 &&
        job.project.assets.single().kind==AssetKind.CRAW && job.compact.uri!=job.project.assets.single().uri
}
