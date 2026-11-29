package org.vorpal.blade.applications.dashboard.model;

import java.io.Serializable;
import java.util.Date;

import javax.persistence.Column;
import javax.persistence.Convert;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;

/// How one call ended, from `v_call_outcome`: of its applications' ends
/// ([EndRow]), the one with the highest rank. A whole call, so it carries no
/// department; the dashboard narrows it as it does a [CallRow]. See [CallRow]
/// for why these map views.
@Entity
@Table(name = "v_call_outcome")
public class OutcomeRow implements Serializable {
	private static final long serialVersionUID = 1L;

	@Id
	@Column(name = "call_id")
	private String callId;

	/// When the call started: what a report's time range filters on, inside
	/// the view.
	@Convert(converter = UtcTimestamp.class)
	@Column(name = "started_at")
	private Date startedAt;

	/// When its last application reported the end.
	@Convert(converter = UtcTimestamp.class)
	@Column(name = "ended_at")
	private Date endedAt;

	/// `completed`, `abandoned`, `declined`, `failed` or `dropped`.
	private String outcome;

	@Column(name = "outcome_rank")
	private Integer outcomeRank;

	private String tenant;

	@Column(name = "cluster_name")
	private String clusterName;

	@Column(name = "vorpal_id")
	private String vorpalId;
}
