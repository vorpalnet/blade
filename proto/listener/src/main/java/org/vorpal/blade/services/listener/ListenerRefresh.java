package org.vorpal.blade.services.listener;

import javax.ejb.Remote;
import javax.ejb.Stateless;

import org.vorpal.blade.framework.v3.media.MediaRefresh;
import org.vorpal.blade.framework.v3.media.MediaRefreshBean;

/// Exposes the framework's [MediaRefresh] door from this WAR, so a call whose engine died is
/// reattached by a surviving one when the media server reports its control session lost. An EJB is
/// only discovered in a WAR's own classes, so each media application declares this one-line
/// subclass; everything it does is in [MediaRefreshBean].
@Stateless(name = MediaRefresh.BEAN_NAME)
@Remote(MediaRefresh.class)
public class ListenerRefresh extends MediaRefreshBean {
}
