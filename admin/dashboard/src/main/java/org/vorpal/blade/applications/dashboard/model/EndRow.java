package org.vorpal.blade.applications.dashboard.model;

import java.io.Serializable;
import java.util.Date;

import javax.persistence.Column;
import javax.persistence.Convert;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;

/// One application's end of one call, judged, from `v_call_ends`: the
/// database decides how each end reads (completed, abandoned, declined, failed
/// or dropped), so a report counts calls by outcome without reading every
/// call. The rules are the view's, in `<Dialect>-analytics-views.sql`. A call
/// through two applications has an end from each; [OutcomeRow] is the call's
/// own outcome. See [CallRow] for why these map views.
@Entity
@Table(name = "v_call_ends")
public class EndRow implements Serializable {
	private static final long serialVersionUID = 1L;

	@Id
	@Column(name = "event_id")
	private String eventId;

	@Column(name = "call_id")
	private String callId;

	/// When the call started: what a report's time range filters on.
	@Convert(converter = UtcTimestamp.class)
	@Column(name = "started_at")
	private Date startedAt;

	@Convert(converter = UtcTimestamp.class)
	@Column(name = "ended_at")
	private Date endedAt;

	private String application;

	/// `completed`, `abandoned`, `declined`, `failed` or `dropped`.
	private String outcome;

	/// Which end decides the call's outcome: dropped 5, completed 4,
	/// abandoned 3, failed 2, declined 1.
	@Column(name = "outcome_rank")
	private Integer outcomeRank;

	private String tenant;

	private String department;

	@Column(name = "cluster_name")
	private String clusterName;

	@Column(name = "vorpal_id")
	private String vorpalId;
}
